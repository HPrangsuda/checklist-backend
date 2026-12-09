package com.acme.checklist.scheduler;

import com.acme.checklist.entity.Machine;
import com.acme.checklist.entity.MaintenanceRecord;
import com.acme.checklist.entity.Department;
import com.acme.checklist.entity.Member;
import com.acme.checklist.entity.enums.RoleType;
import com.acme.checklist.entity.enums.MaintenanceType;
import com.acme.checklist.service.EmailService;
import com.acme.checklist.service.LarkService;
import io.r2dbc.spi.Row;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.data.domain.Sort;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.acme.checklist.scheduler.SchedulerLocks.*;

@Slf4j
@Component
@RequiredArgsConstructor
public class MaintenanceScheduler {

    private final R2dbcEntityTemplate template;
    private final EmailService emailService;
    private final LarkService larkService;
    private final ReactiveTransactionManager transactionManager;

    /** cron ของการแจ้ง ADMIN / DEPARTMENT_ADMIN — ใช้ทั้งตั้งเวลา และเช็คว่า "วันนี้เป็นวันแจ้ง admin" หรือไม่ */
    @Value("${scheduler.maintenance.admins-cron:0 0 9 * * MON}")
    private String adminsCron;

    // ======================================================================
    // Config
    // ======================================================================

    private static final ZoneId ZONE = ZoneId.of("Asia/Bangkok");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** เริ่มแจ้งเตือนเมื่อเหลือไม่เกินกี่วันก่อนถึง due date */
    private static final int DUE_WITHIN_DAYS = 45;
    private static final int RED_WITHIN_DAYS = 7;
    private static final int YELLOW_WITHIN_DAYS = 14;

    /** จำนวนข้อความที่ส่งพร้อมกันสูงสุด (กัน rate limit ของ Lark / SMTP) */
    private static final int SEND_CONCURRENCY = 3;

    /** จำนวนรายการสูงสุดต่อ 1 การ์ด Lark — เกินจะแบ่งเป็นหลายการ์ด */
    private static final int MAX_RECORDS_PER_CARD = 30;

    /** retry สูงสุด 3 ครั้ง รอ 2s → 4s → 8s (ไม่เกิน 10s) */
    private static final int MAX_RETRIES = 3;

    private static final MaintenanceType DEFAULT_TYPE = MaintenanceType.PREVENTIVE;

    /**
     * machine.machine_status ที่ยังต้องแจ้งเตือน
     * เทียบหลัง normalize (ตัวใหญ่, ช่องว่าง/ขีด → _) → "Under Maintenance" = "UNDER_MAINTENANCE"
     */
    private static final Set<String> NOTIFY_MACHINE_STATUSES = Set.of("OPERATIONAL", "UNDER_MAINTENANCE");

    /** maintenance_record.status ที่ถือว่าดำเนินการแล้ว — ปรับให้ตรงกับค่าที่ระบบใช้จริง */
    private static final Set<String> DONE_RECORD_STATUSES = Set.of("COMPLETED", "COMPLETE", "DONE", "CLOSED", "FINISHED");

    // ======================================================================
    // Job 1: คัดลอก maintenance record ไปปีถัดไป (25 ธ.ค. 01:00)
    // ======================================================================

    @Scheduled(cron = "0 0 1 25 12 *", zone = "Asia/Bangkok")
    @SchedulerLock(name = MAINTENANCE_COPY_NEXT_YEAR,
            lockAtLeastFor = COPY_LOCK_AT_LEAST, lockAtMostFor = COPY_LOCK_AT_MOST)
    public void createNextYearMaintenanceRecords() {
        int currentYear = LocalDate.now(ZONE).getYear();
        int nextYear = currentYear + 1;
        DatabaseClient db = template.getDatabaseClient();
        TransactionalOperator tx = TransactionalOperator.create(transactionManager);

        Mono<Void> copy = db.sql("SELECT COUNT(*) AS cnt FROM maintenance_record WHERE years = $1")
                .bind(0, String.valueOf(nextYear))
                .map((row, meta) -> Optional.ofNullable(row.get("cnt", Long.class)).orElse(0L))
                .one()
                .defaultIfEmpty(0L)
                .flatMap(existing -> {
                    if (existing > 0) {
                        log.warn("[M-COPY] Records for year={} already exist ({} records) — skipping", nextYear, existing);
                        return Mono.empty();
                    }

                    // อ่านให้ครบก่อน แล้วค่อย insert (ห้าม insert ระหว่างที่ยัง stream ผล SELECT บน connection เดียวกัน)
                    // ข้ามรายการที่ถูกยกเลิกแล้ว
                    return db.sql("SELECT * FROM maintenance_record WHERE years = $1"
                                    + " AND (is_canceled = FALSE OR is_canceled IS NULL)")
                            .bind(0, String.valueOf(currentYear))
                            .map((row, meta) -> toNextYearRecord(row, nextYear))
                            .all()
                            .collectList()
                            .flatMap(records -> {
                                if (records.isEmpty()) {
                                    log.info("[M-COPY] No maintenance records found for year={} — nothing to copy", currentYear);
                                    return Mono.empty();
                                }
                                log.info("[M-COPY] Creating {} maintenance records for year={}", records.size(), nextYear);

                                return Flux.fromIterable(records)
                                        .concatMap(r -> insertCopy(db, r, nextYear))
                                        .count()
                                        .doOnNext(total -> log.info("[M-COPY] ✓ Created {} records for year={}", total, nextYear))
                                        .then();
                            });
                });

        // ทั้งหมดอยู่ใน transaction เดียว: insert พังกลางทาง → rollback ทั้งหมด รอบหน้าทำใหม่ได้
        tx.transactional(copy)
                .onErrorResume(e -> {
                    log.error("[M-COPY] ✗ Failed — rolled back, no records created for year={}: {}",
                            nextYear, e.getMessage(), e);
                    return Mono.empty();
                })
                .subscribe();
    }

    private MaintenanceRecord toNextYearRecord(Row row, int nextYear) {
        MaintenanceRecord r = new MaintenanceRecord();
        r.setMachineCode(row.get("machine_code", String.class));
        r.setMachineName(row.get("machine_name", String.class));
        r.setRound(row.get("round", Integer.class));
        r.setNote(row.get("note", String.class));
        r.setMaintenanceType(parseMaintenanceType(row.get("maintenance_type", String.class)));
        LocalDate dueDate = row.get("due_date", LocalDate.class);
        r.setDueDate(dueDate != null ? dueDate.withYear(nextYear) : null);   // 29 ก.พ. → 28 ก.พ. อัตโนมัติ
        LocalDate planDate = row.get("plan_date", LocalDate.class);
        r.setPlanDate(planDate != null ? planDate.withYear(nextYear) : null);
        r.setYears(String.valueOf(nextYear));
        r.setIsCanceled(false);
        // start_date, actual_date, status, maintenance_by, responsible_maintenance, attachment,
        // checklist_record_id, canceled_at ไม่ได้ถูก insert → เป็น null ในปีใหม่โดยอัตโนมัติ
        return r;
    }

    /** ค่าใน DB ที่ไม่ตรง enum ไม่ทำให้ทั้ง job พัง — ใช้ค่า default แล้ว log เตือน */
    private MaintenanceType parseMaintenanceType(String value) {
        if (value == null || value.isBlank()) return DEFAULT_TYPE;
        try {
            return MaintenanceType.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.warn("[M-COPY] Unknown maintenance_type='{}' — using {}", value, DEFAULT_TYPE);
            return DEFAULT_TYPE;
        }
    }

    private Mono<Long> insertCopy(DatabaseClient db, MaintenanceRecord r, int nextYear) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                INSERT INTO maintenance_record
                (machine_code, machine_name, years, round, due_date, plan_date, note, maintenance_type, is_canceled)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)
                """);

        spec = bindNullable(spec, 0, r.getMachineCode(), String.class);
        spec = bindNullable(spec, 1, r.getMachineName(), String.class);
        spec = spec.bind(2, String.valueOf(nextYear));
        spec = bindNullable(spec, 3, r.getRound(), Integer.class);
        spec = bindNullable(spec, 4, r.getDueDate(), LocalDate.class);
        spec = bindNullable(spec, 5, r.getPlanDate(), LocalDate.class);
        spec = bindNullable(spec, 6, r.getNote(), String.class);
        spec = spec.bind(7, (r.getMaintenanceType() != null ? r.getMaintenanceType() : DEFAULT_TYPE).name());
        spec = spec.bind(8, Boolean.FALSE);

        return spec.then()
                .doOnSuccess(v -> log.debug("[M-COPY] ✓ Inserted machineCode={}, round={}, year={}",
                        r.getMachineCode(), r.getRound(), nextYear))
                .doOnError(e -> log.error("[M-COPY] ✗ Insert failed machineCode={}, round={}: {}",
                        r.getMachineCode(), r.getRound(), e.getMessage()))
                .thenReturn(1L);
    }

    private <T> DatabaseClient.GenericExecuteSpec bindNullable(
            DatabaseClient.GenericExecuteSpec spec, int index, T value, Class<T> type) {
        return value != null ? spec.bind(index, value) : spec.bindNull(index, type);
    }

    // ======================================================================
    // Job 2–3: แจ้งเตือน
    // ======================================================================

    /** ผู้รับผิดชอบ + หัวหน้างาน: จันทร์–ศุกร์ 09:00 */
    @Scheduled(cron = "0 0 9 * * MON-FRI", zone = "Asia/Bangkok")
    @SchedulerLock(name = MAINTENANCE_NOTIFY_DAILY,
            lockAtLeastFor = NOTIFY_LOCK_AT_LEAST, lockAtMostFor = NOTIFY_LOCK_AT_MOST)
    public void sendDailyToResponsibleAndSupervisor() {
        runNotifyJob("RESPONSIBLE_SUPERVISOR",
                records -> notifyByMachineRole(records, Role.RESPONSIBLE_SUPERVISOR));
    }

    /** ผู้จัดการ: จันทร์และพุธ 09:15 */
    @Scheduled(cron = "0 15 9 * * MON,WED", zone = "Asia/Bangkok")
    @SchedulerLock(name = MAINTENANCE_NOTIFY_MANAGER,
            lockAtLeastFor = NOTIFY_LOCK_AT_LEAST, lockAtMostFor = NOTIFY_LOCK_AT_MOST)
    public void sendWeeklyToManager() {
        runNotifyJob("MANAGER",
                records -> notifyByMachineRole(records, Role.MANAGER));
    }

    /**
     * ADMIN และ DEPARTMENT_ADMIN: ค่าเริ่มต้นทุกวันจันทร์ 09:00
     * - ADMIN            : ได้รับทุกรายการ (ของเครื่องที่ยังต้องแจ้ง)
     * - DEPARTMENT_ADMIN : เฉพาะเครื่องที่อยู่แผนกเดียวกับตัวเอง
     * ทำทีละ role และแยก error กัน
     *
     * เปลี่ยนเวลาได้โดยไม่ต้องแก้โค้ด ผ่าน property scheduler.maintenance.admins-cron
     * (เช่นตอนทดสอบ) — ไม่ตั้งค่าจะใช้ 0 0 9 * * MON
     */
    @Scheduled(cron = "${scheduler.maintenance.admins-cron:0 0 9 * * MON}", zone = "Asia/Bangkok")
    @SchedulerLock(name = MAINTENANCE_NOTIFY_ADMINS,
            lockAtLeastFor = NOTIFY_LOCK_AT_LEAST, lockAtMostFor = NOTIFY_LOCK_AT_MOST)
    public void sendWeeklyToAdmins() {
        runNotifyJob("ADMINS", records ->
                notifyAdmins(records, Role.ADMIN)
                        .onErrorResume(e -> logRoleFailure(Role.ADMIN, e))
                        .then(Mono.defer(() -> notifyAdmins(records, Role.DEPARTMENT_ADMIN))
                                .onErrorResume(e -> logRoleFailure(Role.DEPARTMENT_ADMIN, e))));
    }

    private Mono<Void> logRoleFailure(Role role, Throwable e) {
        log.error("[M-JOB][{}] ✗ Failed: {}", role, e.getMessage(), e);
        return Mono.empty();
    }

    private void runNotifyJob(String jobName, Function<List<MaintenanceRecord>, Mono<Void>> action) {
        long startedAt = System.currentTimeMillis();
        log.info("[M-JOB][{}] ▶ start", jobName);

        fetchDueMaintenances()
                .collectList()
                .flatMap(records -> {
                    if (records.isEmpty()) {
                        log.info("[M-JOB][{}] No maintenance due within {} days — nothing to send", jobName, DUE_WITHIN_DAYS);
                        return Mono.empty();
                    }
                    log.info("[M-JOB][{}] {} maintenance records due within {} days", jobName, records.size(), DUE_WITHIN_DAYS);
                    return action.apply(records);
                })
                .doOnSuccess(v -> log.info("[M-JOB][{}] ■ done in {} ms", jobName, System.currentTimeMillis() - startedAt))
                .onErrorResume(e -> {
                    log.error("[M-JOB][{}] ✗ Failed after {} ms: {}",
                            jobName, System.currentTimeMillis() - startedAt, e.getMessage(), e);
                    return Mono.empty();
                })
                .subscribe();
    }

    /**
     * รายการที่ต้องแจ้ง:
     * 1) due_date ภายใน DUE_WITHIN_DAYS วัน (รวมที่เลยกำหนด)
     * 2) ยังไม่ดำเนินการ: start_date และ actual_date เป็น null และ status ไม่อยู่ใน DONE_RECORD_STATUSES
     *    และ record ไม่ถูกยกเลิก (is_canceled = false / null)
     * 3) เครื่องมีอยู่ในตาราง machine, machine_status อยู่ใน NOTIFY_MACHINE_STATUSES
     *    และยังไม่ถูกยกเลิก (cancel_date ว่าง หรือยังไม่ถึง)
     * กรองที่จุดนี้จุดเดียว → ทุก job / ทุก role ได้ผลเหมือนกัน
     */
    private Flux<MaintenanceRecord> fetchDueMaintenances() {
        LocalDate today = LocalDate.now(ZONE);
        LocalDate dueLimit = today.plusDays(DUE_WITHIN_DAYS);

        return template.select(
                        Query.query(
                                Criteria.where("due_date").lessThanOrEquals(dueLimit)
                                        .and("start_date").isNull()
                                        .and("actual_date").isNull()
                                        .and(Criteria.where("is_canceled").isFalse()
                                                .or("is_canceled").isNull())
                        ).sort(Sort.by("due_date").ascending()),
                        MaintenanceRecord.class
                )
                .filter(r -> r.getDueDate() != null)
                .filter(r -> {
                    boolean done = DONE_RECORD_STATUSES.contains(normalizeStatus(r.getStatus()));
                    if (done) {
                        log.debug("[M-FETCH] skip id={}, machineCode={} — record status={}",
                                r.getId(), r.getMachineCode(), r.getStatus());
                    }
                    return !done;
                })
                .collectList()
                .flatMapMany(records -> {
                    Set<String> codes = records.stream()
                            .map(MaintenanceRecord::getMachineCode)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toSet());
                    if (codes.isEmpty()) return Flux.<MaintenanceRecord>empty();   // กัน IN () ว่าง

                    return template.select(Query.query(Criteria.where("machine_code").in(codes)), Machine.class)
                            .collectList()
                            .flatMapMany(machines -> {
                                Set<String> activeCodes = new HashSet<>();
                                Map<String, String> inactive = new TreeMap<>();
                                for (Machine m : machines) {
                                    if (m.getMachineCode() == null) continue;
                                    if (isNotifiableMachine(m, today)) {
                                        activeCodes.add(m.getMachineCode());
                                    } else {
                                        inactive.putIfAbsent(m.getMachineCode(),
                                                "status=" + m.getMachineStatus()
                                                        + (m.getCancelDate() != null ? ", cancel_date=" + m.getCancelDate() : ""));
                                    }
                                }
                                // machine_code ซ้ำ: ถ้ามีอย่างน้อย 1 แถวที่ยังใช้งาน ถือว่ายังต้องแจ้ง
                                inactive.keySet().removeAll(activeCodes);

                                Set<String> missing = new TreeSet<>(codes);
                                missing.removeAll(activeCodes);
                                missing.removeAll(inactive.keySet());

                                if (!inactive.isEmpty()) {
                                    log.info("[M-FETCH] skip {} machine(s) not in {} or cancelled: {}",
                                            inactive.size(), NOTIFY_MACHINE_STATUSES, inactive);
                                }
                                if (!missing.isEmpty()) {
                                    log.warn("[M-FETCH] skip {} machineCode(s) with maintenance due but no machine record: {}",
                                            missing.size(), missing);
                                }

                                return Flux.fromIterable(records)   // ลำดับ due_date เดิมยังอยู่
                                        .filter(r -> r.getMachineCode() != null && activeCodes.contains(r.getMachineCode()));
                            });
                })
                .doOnNext(r -> log.debug("[M-FETCH] id={}, machineCode={}, round={}, dueDate={}",
                        r.getId(), r.getMachineCode(), r.getRound(), r.getDueDate()));
    }

    /** เครื่องยังต้องแจ้งเตือนหรือไม่: machine_status ถูกต้อง และยังไม่ถูกยกเลิก */
    private boolean isNotifiableMachine(Machine m, LocalDate today) {
        if (!NOTIFY_MACHINE_STATUSES.contains(normalizeStatus(m.getMachineStatus()))) return false;
        return m.getCancelDate() == null || m.getCancelDate().isAfter(today);
    }

    /** "Under Maintenance", "under-maintenance", "UNDER_MAINTENANCE" → "UNDER_MAINTENANCE" (รองรับทั้ง String และ enum) */
    private String normalizeStatus(Object status) {
        if (status == null) return "";
        return String.valueOf(status).trim().toUpperCase(Locale.ROOT).replaceAll("[\\s\\-]+", "_");
    }

    // ======================================================================
    // หาผู้รับจาก machine
    // ======================================================================

    private Mono<Void> notifyByMachineRole(List<MaintenanceRecord> records, Role role) {

        Map<String, List<MaintenanceRecord>> byMachineCode = records.stream()
                .filter(r -> r.getMachineCode() != null)
                .collect(Collectors.groupingBy(MaintenanceRecord::getMachineCode));

        if (byMachineCode.isEmpty()) return Mono.empty();

        LocalDate today = LocalDate.now(ZONE);

        return template.select(
                        Query.query(Criteria.where("machine_code").in(byMachineCode.keySet())),
                        Machine.class
                )
                // machine_code ซ้ำ (เช่น เครื่องเก่าที่ยกเลิกแล้ว) → ใช้เฉพาะแถวที่ยังใช้งาน
                .filter(m -> isNotifiableMachine(m, today))
                .collectList()
                .flatMap(machines -> {
                    Set<String> foundCodes = machines.stream()
                            .map(Machine::getMachineCode)
                            .filter(Objects::nonNull)
                            .collect(Collectors.toSet());
                    byMachineCode.keySet().stream()
                            .filter(code -> !foundCodes.contains(code))
                            .forEach(code -> log.warn("[M-{}] machineCode={} has maintenance due but no active machine record — nobody notified",
                                    role, code));

                    Map<Long, Map<Long, MaintenanceRecord>> byPersonMap = new HashMap<>();

                    machines.forEach(machine -> {
                        List<MaintenanceRecord> machineRecords =
                                byMachineCode.getOrDefault(machine.getMachineCode(), List.of());
                        if (machineRecords.isEmpty()) return;

                        List<Long> personIds = switch (role) {
                            case RESPONSIBLE_SUPERVISOR -> Stream.of(
                                            machine.getResponsiblePersonId(),
                                            machine.getSupervisorId())
                                    .filter(Objects::nonNull)
                                    .distinct()
                                    .toList();
                            case MANAGER -> Stream.of(machine.getManagerId())
                                    .filter(Objects::nonNull)
                                    .toList();
                            // admin roles ไม่ได้ผูกกับ machine — ใช้ notifyAdmins แทน
                            case DEPARTMENT_ADMIN, ADMIN -> List.of();
                        };

                        if (personIds.isEmpty()) {
                            log.warn("[M-{}] machineCode={} has no assigned person for this role — nobody notified",
                                    role, machine.getMachineCode());
                            return;
                        }

                        personIds.forEach(personId -> {
                            Map<Long, MaintenanceRecord> existing =
                                    byPersonMap.computeIfAbsent(personId, k -> new LinkedHashMap<>());
                            machineRecords.forEach(r -> existing.put(r.getId(), r));
                        });
                    });

                    Map<Long, List<MaintenanceRecord>> byPerson = new HashMap<>();
                    byPersonMap.forEach((personId, recs) -> byPerson.put(personId, new ArrayList<>(recs.values())));

                    if (byPerson.isEmpty()) {
                        log.warn("[M-{}] No recipients resolved — nothing to send", role);
                        return Mono.empty();
                    }
                    // วันที่มีแจ้ง admin: คนที่เป็น ADMIN / DEPARTMENT_ADMIN จะได้ชุดรวมจาก job admin แทน
                    return excludeAdminsOnAdminDay(byPerson, role)
                            .flatMap(filtered -> filtered.isEmpty() ? Mono.<Void>empty() : sendToMembers(filtered, role));
                });
    }

    // ======================================================================
    // หาผู้รับ: ADMIN / DEPARTMENT_ADMIN
    // - role อยู่ในคอลัมน์ member.role_type (enum RoleType) และนับเฉพาะ status = ACTIVE
    // - แผนกของ admin = member.department_id, แผนกของเครื่อง = machine.department
    //   เทียบกันผ่านตาราง department (รองรับทั้งรหัส / ชื่อ / id) ด้วย DepartmentMatcher
    // ======================================================================

    private Mono<Void> notifyAdmins(List<MaintenanceRecord> records, Role role) {

        Mono<List<Member>> adminsMono = template.select(
                Query.query(Criteria.where("role_type").is(toRoleType(role).name())
                        .and("status").is("ACTIVE")),
                Member.class
        ).collectList();

        if (role == Role.ADMIN) {
            // records ผ่านการกรองสถานะเครื่อง / งานที่ทำแล้ว จาก fetchDueMaintenances มาแล้ว
            return adminsMono.flatMap(admins -> {
                if (admins.isEmpty()) {
                    log.warn("[M-{}] No active members with this role — skipping", role);
                    return Mono.empty();
                }
                Map<Long, List<MaintenanceRecord>> byPerson = new HashMap<>();
                admins.forEach(a -> byPerson.put(a.getId(), records));
                return sendToMembers(byPerson, role);
            });
        }

        Set<String> machineCodes = records.stream()
                .map(MaintenanceRecord::getMachineCode)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        if (machineCodes.isEmpty()) return Mono.empty();

        LocalDate today = LocalDate.now(ZONE);

        Mono<List<Machine>> machinesMono = template.select(
                Query.query(Criteria.where("machine_code").in(machineCodes)),
                Machine.class
        ).filter(m -> isNotifiableMachine(m, today)).collectList();

        Mono<List<Department>> departmentsMono = template.select(Query.empty(), Department.class).collectList();

        return Mono.zip(adminsMono, machinesMono, departmentsMono)
                .flatMap(tuple -> {
                    List<Member> admins = tuple.getT1();
                    List<Machine> machines = tuple.getT2();
                    DepartmentMatcher matcher = DepartmentMatcher.of(tuple.getT3());

                    if (admins.isEmpty()) {
                        log.warn("[M-{}] No active members with this role — skipping", role);
                        return Mono.empty();
                    }

                    // แผนก (key กลาง) → machine codes
                    Map<String, Set<String>> codesByDept = new HashMap<>();
                    Set<String> unresolvedMachineDepts = new TreeSet<>();
                    for (Machine m : machines) {
                        if (m.getMachineCode() == null) continue;
                        String deptKey = matcher.resolve(m.getDepartment());
                        if (deptKey == null) {
                            unresolvedMachineDepts.add(String.valueOf(m.getDepartment()));
                            continue;
                        }
                        codesByDept.computeIfAbsent(deptKey, k -> new HashSet<>()).add(m.getMachineCode());
                    }
                    if (!unresolvedMachineDepts.isEmpty()) {
                        log.warn("[M-{}] machine.department values not found in department table: {}",
                                role, unresolvedMachineDepts);
                    }

                    Map<Long, List<MaintenanceRecord>> byPerson = new HashMap<>();

                    admins.forEach(admin -> {
                        // เครื่องในแผนก + เครื่องที่ตัวเองเป็นผู้รับผิดชอบ/หัวหน้างาน/ผู้จัดการ
                        // → วันแจ้ง admin ได้ข้อความชุดเดียวที่ครบทุกรายการ
                        Set<String> codes = new HashSet<>(personalMachineCodes(machines, admin.getId()));

                        String deptKey = matcher.resolve(admin.getDepartmentId());
                        if (deptKey == null) {
                            log.warn("[M-{}] memberId={} department_id='{}' not found in department table — only personal machines included",
                                    role, admin.getId(), admin.getDepartmentId());
                        } else {
                            codes.addAll(codesByDept.getOrDefault(deptKey, Set.of()));
                        }

                        List<MaintenanceRecord> adminRecords = records.stream()
                                .filter(r -> r.getMachineCode() != null && codes.contains(r.getMachineCode()))
                                .toList();
                        if (adminRecords.isEmpty()) {
                            log.info("[M-{}] memberId={} (department_id={}) — nothing due",
                                    role, admin.getId(), admin.getDepartmentId());
                            return;
                        }
                        byPerson.put(admin.getId(), adminRecords);
                    });

                    if (byPerson.isEmpty()) return Mono.empty();
                    return sendToMembers(byPerson, role);
                });
    }

    private Set<String> personalMachineCodes(List<Machine> machines, Long memberId) {
        return machines.stream()
                .filter(m -> m.getMachineCode() != null && (
                        memberId.equals(m.getResponsiblePersonId())
                                || memberId.equals(m.getSupervisorId())
                                || memberId.equals(m.getManagerId())))
                .map(Machine::getMachineCode)
                .collect(Collectors.toSet());
    }

    /**
     * วันที่มีแจ้ง admin: ตัด ADMIN / DEPARTMENT_ADMIN ออกจากการแจ้งตาม role อื่น
     * เพราะชุดของ admin ครอบคลุมรายการเหล่านั้นอยู่แล้ว → ได้รับแค่ชุดเดียว
     * วันอื่น (เช่น พุธของ MANAGER) ส่งตามปกติ
     */
    private Mono<Map<Long, List<MaintenanceRecord>>> excludeAdminsOnAdminDay(Map<Long, List<MaintenanceRecord>> byPerson, Role role) {
        if (!isAdminNotifyDay()) return Mono.just(byPerson);

        return template.select(
                        Query.query(Criteria.where("id").in(byPerson.keySet())
                                .and("role_type").in(RoleType.ADMIN.name(), RoleType.DEPARTMENT_ADMIN.name())
                                .and("status").is("ACTIVE")),
                        Member.class)
                .map(Member::getId)
                .collect(Collectors.toSet())
                .map(adminIds -> {
                    if (adminIds.isEmpty()) return byPerson;
                    log.info("[M-{}] Admin notification day — skip {} admin member(s) here (they get the combined admin message): {}",
                            role, adminIds.size(), adminIds);
                    Map<Long, List<MaintenanceRecord>> filtered = new HashMap<>(byPerson);
                    filtered.keySet().removeAll(adminIds);
                    return filtered;
                });
    }

    /** วันนี้ตรงกับ cron ของการแจ้ง admin หรือไม่ */
    private boolean isAdminNotifyDay() {
        try {
            LocalDate today = LocalDate.now(ZONE);
            ZonedDateTime next = CronExpression.parse(adminsCron).next(today.atStartOfDay(ZONE).minusSeconds(1));
            return next != null && next.toLocalDate().equals(today);
        } catch (IllegalArgumentException e) {
            log.warn("[M-ADMIN] invalid admins cron '{}' — admins will also get role-based messages: {}", adminsCron, e.getMessage());
            return false;
        }
    }

    private RoleType toRoleType(Role role) {
        return switch (role) {
            case ADMIN -> RoleType.ADMIN;
            case DEPARTMENT_ADMIN -> RoleType.DEPARTMENT_ADMIN;
            default -> throw new IllegalArgumentException("Not an admin role: " + role);
        };
    }

    // ======================================================================
    // ส่งข้อความ (Email + Lark)
    // ======================================================================

    private Mono<Void> sendToMembers(Map<Long, List<MaintenanceRecord>> rawByPerson, Role role) {

        // เรียงตามแผนก → due date ทำหลัง resolve ชื่อแผนก (ดูด้านล่าง)
        Map<Long, List<MaintenanceRecord>> byPerson = rawByPerson;
        Set<Long> memberIds = byPerson.keySet();
        log.info("[M-SEND][{}] Recipients={}", role, memberIds.size());

        return template.select(
                        Query.query(Criteria.where("id").in(memberIds)),
                        Member.class
                )
                .collectList()
                .flatMap(members -> {
                    if (members.isEmpty()) {
                        log.warn("[M-SEND][{}] No members found for memberIds={} — skipping", role, memberIds);
                        return Mono.empty();
                    }

                    Set<Long> foundIds = members.stream().map(Member::getId).collect(Collectors.toSet());
                    memberIds.stream()
                            .filter(id -> !foundIds.contains(id))
                            .forEach(id -> log.warn("[M-SEND][{}] memberId={} not found in member table — skipped", role, id));

                    SendStats stats = new SendStats();
                    LocalDate today = LocalDate.now(ZONE);

                    return Mono.zip(resolveResponsibleNames(byPerson, role), resolveDepartmentLabels(byPerson, role))
                            .flatMap(labels -> {
                                Map<Long, String> responsible = labels.getT1();
                                Map<Long, String> depts       = labels.getT2();
                                // แบ่งตามแผนก: เรียงแผนก → due date → machine code
                                Map<Long, List<MaintenanceRecord>> sorted = sortByDepartment(byPerson, depts);
                                return Mono.when(
                                        sendEmails(members, sorted, role, today, stats, responsible, depts),
                                        sendLarkMessages(members, sorted, role, today, stats, responsible, depts));
                            })
                            .doFinally(signal -> log.info(
                                    "[M-SEND][{}] SUMMARY members={} | email ok={} fail={} skip={} | lark cards ok={} fail={} | lark members skip={}",
                                    role, members.size(),
                                    stats.emailOk.get(), stats.emailFail.get(), stats.emailSkip.get(),
                                    stats.larkOk.get(), stats.larkFail.get(), stats.larkSkip.get()));
                });
    }

    // ---------------------------------------------------------------- Email

    private Mono<Void> sendEmails(List<Member> members,
                                  Map<Long, List<MaintenanceRecord>> byPerson,
                                  Role role,
                                  LocalDate today,
                                  SendStats stats,
                                  Map<Long, String> responsible,
                                  Map<Long, String> depts) {
        String subject = "Maintenance Due Date Reminder - " + today.format(DateTimeFormatter.ISO_DATE);

        return Flux.fromIterable(members)
                .flatMap(member -> {
                    List<MaintenanceRecord> records = byPerson.getOrDefault(member.getId(), List.of());
                    if (records.isEmpty()) return Mono.empty();

                    if (member.getEmail() == null || member.getEmail().isBlank()) {
                        stats.emailSkip.incrementAndGet();
                        log.warn("[M-SEND][{}] memberId={} has no email — skipped", role, member.getId());
                        return Mono.empty();
                    }

                    String content = buildEmailContent(records, today, responsible, depts);

                    return emailService.sendReminder(member.getEmail(), subject, content)
                            .retryWhen(retrySpec("email memberId=" + member.getId()))
                            .doOnSuccess(v -> {
                                stats.emailOk.incrementAndGet();
                                log.info("[M-SEND][{}] ✓ Email sent memberId={}, records={}",
                                        role, member.getId(), records.size());
                            })
                            .onErrorResume(e -> {
                                stats.emailFail.incrementAndGet();
                                log.error("[M-SEND][{}] ✗ Email FAILED memberId={}, email={}: {}",
                                        role, member.getId(), member.getEmail(), rootMessage(e));
                                return Mono.empty();
                            });
                }, SEND_CONCURRENCY)
                .then();
    }

    // ---------------------------------------------------------------- Lark

    private Mono<Void> sendLarkMessages(List<Member> members,
                                        Map<Long, List<MaintenanceRecord>> byPerson,
                                        Role role,
                                        LocalDate today,
                                        SendStats stats,
                                        Map<Long, String> responsible,
                                        Map<Long, String> depts) {

        Map<String, List<Long>> memberIdsByMobileKey = new LinkedHashMap<>();
        Map<String, String> e164ByMobileKey = new LinkedHashMap<>();

        members.forEach(m -> {
            if (byPerson.getOrDefault(m.getId(), List.of()).isEmpty()) return;

            String e164 = toInternationalFormat(m.getMobiles());
            if (e164 == null) {
                stats.larkSkip.incrementAndGet();
                log.warn("[M-SEND][{}] memberId={} has no valid mobile — Lark skipped", role, m.getId());
                return;
            }
            String key = mobileKey(e164);
            memberIdsByMobileKey.computeIfAbsent(key, k -> new ArrayList<>()).add(m.getId());
            e164ByMobileKey.putIfAbsent(key, e164);
        });

        if (memberIdsByMobileKey.isEmpty()) {
            log.warn("[M-SEND][{}] No valid mobiles — skipping Lark", role);
            return Mono.empty();
        }

        Mono<Map<String, String>> openIdByKeyMono = Flux.fromIterable(new ArrayList<>(e164ByMobileKey.values()))
                .buffer(LarkService.MAX_MOBILES_PER_REQUEST)
                .concatMap(batch -> larkService.batchGetOpenIdsByMobile(batch)
                        .retryWhen(retrySpec("lark openId lookup (" + batch.size() + " mobiles)"))
                        .onErrorResume(e -> {
                            log.error("[M-SEND][{}] ✗ Lark openId lookup FAILED for {} mobiles: {}",
                                    role, batch.size(), rootMessage(e));
                            return Mono.just(Map.<String, String>of());
                        }))
                .collect(() -> new HashMap<String, String>(),
                        (acc, part) -> part.forEach((mobile, openId) -> {
                            String key = mobileKey(toInternationalFormat(mobile));
                            if (key != null) acc.put(key, openId);
                        }))
                .map(Collections::unmodifiableMap);

        return openIdByKeyMono.flatMap(openIdByKey ->
                Flux.fromIterable(memberIdsByMobileKey.entrySet())
                        .flatMapIterable(entry -> entry.getValue().stream()
                                .map(memberId -> Map.entry(entry.getKey(), memberId))
                                .toList())
                        .flatMap(pair -> {
                            Long memberId = pair.getValue();
                            String openId = openIdByKey.get(pair.getKey());

                            if (openId == null) {
                                stats.larkSkip.incrementAndGet();
                                log.warn("[M-SEND][{}] memberId={} — mobile not found in Lark "
                                        + "(check app availability scope / mobile in Lark directory) — skipped", role, memberId);
                                return Mono.empty();
                            }
                            return sendLarkCards(openId, memberId, byPerson.get(memberId), role, today, stats, responsible, depts);
                        }, SEND_CONCURRENCY)
                        .then());
    }

    private Mono<Void> sendLarkCards(String openId, Long memberId, List<MaintenanceRecord> records,
                                     Role role, LocalDate today, SendStats stats,
                                     Map<Long, String> responsible,
                                     Map<Long, String> depts) {
        List<List<MaintenanceRecord>> pages = partition(records, MAX_RECORDS_PER_CARD);
        // จำนวนรายการต่อแผนก (ทั้งหมดของคนนี้ ไม่ใช่แค่การ์ดหน้านี้)
        Map<String, Long> deptCounts = records.stream()
                .collect(Collectors.groupingBy(r -> departmentOf(r, depts), Collectors.counting()));
        int totalPages = pages.size();

        return Flux.range(0, totalPages)
                .concatMap(i -> {
                    int page = i + 1;
                    String card = buildLarkCard(pages.get(i), role, page, totalPages, records.size(), today, responsible, depts, deptCounts);
                    String dedupeKey = idempotencyKey(today, role, memberId, page);

                    return larkService.sendCardMessage(openId, card, dedupeKey)
                            .retryWhen(retrySpec("lark memberId=" + memberId + " card=" + page + "/" + totalPages))
                            .doOnSuccess(v -> {
                                stats.larkOk.incrementAndGet();
                                log.info("[M-SEND][{}] ✓ Lark sent memberId={}, card={}/{}, records={}",
                                        role, memberId, page, totalPages, pages.get(page - 1).size());
                            })
                            .onErrorResume(e -> {
                                stats.larkFail.incrementAndGet();
                                log.error("[M-SEND][{}] ✗ Lark FAILED memberId={}, card={}/{}: {}",
                                        role, memberId, page, totalPages, rootMessage(e));
                                return Mono.empty();
                            });
                })
                .then();
    }

    // ======================================================================
    // ผู้รับผิดชอบของแต่ละรายการ (แสดงใน Email / Lark)
    // Maintenance: maintenance_record.responsible_maintenance เก็บ member id
    //              (รองรับหลาย id คั่นด้วย , ; หรือช่องว่าง) → แปลงเป็นชื่อจากตาราง member
    // ======================================================================

    /** คืน map: maintenance record id → ชื่อผู้รับผิดชอบ */
    private Mono<Map<Long, String>> resolveResponsibleNames(Map<Long, List<MaintenanceRecord>> byPerson, Role role) {
        Map<Long, MaintenanceRecord> recordsById = distinctRecords(byPerson);

        Map<Long, List<Long>> memberIdsByRecord = new HashMap<>();
        recordsById.forEach((id, r) -> {
            List<Long> ids = parseMemberIds(r.getResponsibleMaintenance());
            if (!ids.isEmpty()) memberIdsByRecord.put(id, ids);
        });

        Set<Long> memberIds = memberIdsByRecord.values().stream()
                .flatMap(List::stream)
                .collect(Collectors.toSet());
        if (memberIds.isEmpty()) return Mono.just(new HashMap<>());

        return template.select(Query.query(Criteria.where("id").in(memberIds)), Member.class)
                .collectMap(Member::getId, this::displayName)
                .map(nameById -> {
                    Map<Long, String> out = new HashMap<>();
                    memberIdsByRecord.forEach((recordId, ids) -> {
                        String names = ids.stream()
                                .map(nameById::get)
                                .filter(Objects::nonNull)
                                .distinct()
                                .collect(Collectors.joining(", "));
                        if (!names.isBlank()) out.put(recordId, names);
                    });
                    Set<Long> missing = new TreeSet<>(memberIds);
                    missing.removeAll(nameById.keySet());
                    if (!missing.isEmpty()) {
                        log.warn("[M-SEND][{}] responsible_maintenance member ids not found: {}", role, missing);
                    }
                    return out;
                })
                .onErrorResume(e -> {
                    log.warn("[M-SEND][{}] Cannot load responsible names — sending without them: {}", role, e.getMessage());
                    return Mono.just(new HashMap<>());
                });
    }

    /** แปลงค่าใน responsible_maintenance เป็นรายการ member id (ข้ามค่าที่ไม่ใช่ตัวเลข) */
    private List<Long> parseMemberIds(Object value) {
        if (value == null) return List.of();
        if (value instanceof Number n) return List.of(n.longValue());
        List<Long> ids = new ArrayList<>();
        for (String part : String.valueOf(value).split("[,;\\s]+")) {
            if (part.isBlank()) continue;
            try {
                ids.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException e) {
                log.debug("[M-SEND] responsible_maintenance value '{}' is not a member id — ignored", part);
            }
        }
        return ids;
    }

    private String displayName(Member m) {
        String name = ((m.getFirstName() != null ? m.getFirstName() : "") + " "
                + (m.getLastName() != null ? m.getLastName() : "")).trim();
        if (!name.isEmpty()) return name;
        return m.getUserName() != null ? m.getUserName() : String.valueOf(m.getId());
    }

    private Map<Long, MaintenanceRecord> distinctRecords(Map<Long, List<MaintenanceRecord>> byPerson) {
        Map<Long, MaintenanceRecord> out = new LinkedHashMap<>();
        byPerson.values().forEach(list -> list.forEach(r -> {
            if (r.getId() != null) out.putIfAbsent(r.getId(), r);
        }));
        return out;
    }

    private String responsibleOf(MaintenanceRecord r, Map<Long, String> responsible) {
        if (r.getId() == null) return "-";
        String name = responsible.get(r.getId());
        return (name == null || name.isBlank()) ? "-" : name;
    }

    // ======================================================================
    // แผนกของแต่ละรายการ (ใช้แบ่งกลุ่มใน Email / Lark)
    // machine.department (department_code) → ตาราง department → "ชื่อแผนก - division"
    // ======================================================================

    private static final String UNASSIGNED_DEPT = "ไม่ระบุแผนก";

    /** คืน map: record id → ชื่อแผนก (หาไม่เจอ = ไม่มีใน map → แสดงเป็น "ไม่ระบุแผนก") */
    private Mono<Map<Long, String>> resolveDepartmentLabels(Map<Long, List<MaintenanceRecord>> byPerson, Role role) {
        Map<Long, MaintenanceRecord> recordsById = distinctRecords(byPerson);
        Set<String> codes = recordsById.values().stream()
                .map(MaintenanceRecord::getMachineCode)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (codes.isEmpty()) return Mono.just(new HashMap<>());

        LocalDate today = LocalDate.now(ZONE);

        return template.select(Query.query(Criteria.where("machine_code").in(codes)), Machine.class)
                .filter(m -> m.getMachineCode() != null
                        && isNotifiableMachine(m, today)
                        && m.getDepartment() != null && !m.getDepartment().isBlank())
                // machine_code ซ้ำ → ใช้แถวแรกที่ยังใช้งาน
                .collect(() -> new HashMap<String, String>(),
                        (acc, m) -> acc.putIfAbsent(m.getMachineCode(), m.getDepartment().trim()))
                .flatMap(deptCodeByMachine -> {
                    Set<String> deptCodes = new HashSet<>(deptCodeByMachine.values());
                    Mono<Map<String, String>> labelByCodeMono = deptCodes.isEmpty()
                            ? Mono.just(Map.of())
                            : template.select(Query.query(Criteria.where("department_code").in(deptCodes)), Department.class)
                            .filter(d -> d.getDepartmentCode() != null)
                            .collect(() -> new HashMap<String, String>(),
                                    (acc, d) -> acc.putIfAbsent(d.getDepartmentCode(), departmentLabel(d)));

                    return labelByCodeMono.map(labelByCode -> {
                        Map<Long, String> out = new HashMap<>();
                        recordsById.forEach((id, r) -> {
                            String code = deptCodeByMachine.get(r.getMachineCode());
                            // ไม่พบในตาราง department → ใช้รหัสแผนกแทน
                            if (code != null) out.put(id, labelByCode.getOrDefault(code, code));
                        });
                        return out;
                    });
                })
                .onErrorResume(e -> {
                    log.warn("[M-SEND][{}] Cannot load departments — sending without grouping: {}", role, e.getMessage());
                    return Mono.just(new HashMap<>());
                });
    }

    /** "ชื่อแผนก - division" (แบบเดียวกับ MachineService.buildDeptLabel) */
    private String departmentLabel(Department d) {
        String name = d.getDepartment() != null && !d.getDepartment().isBlank()
                ? d.getDepartment().trim() : d.getDepartmentCode();
        return d.getDivision() != null && !d.getDivision().isBlank() ? name + " - " + d.getDivision().trim() : name;
    }

    private String departmentOf(MaintenanceRecord r, Map<Long, String> depts) {
        String d = r.getId() != null ? depts.get(r.getId()) : null;
        return (d == null || d.isBlank()) ? UNASSIGNED_DEPT : d;
    }

    /** เรียง: แผนก (ไม่ระบุแผนกไว้ท้าย) → due date → machine code */
    private Map<Long, List<MaintenanceRecord>> sortByDepartment(Map<Long, List<MaintenanceRecord>> byPerson, Map<Long, String> depts) {
        Comparator<MaintenanceRecord> order = Comparator
                .comparing(((MaintenanceRecord r) -> UNASSIGNED_DEPT.equals(departmentOf(r, depts))))
                .thenComparing(r -> departmentOf(r, depts))
                .thenComparing(MaintenanceRecord::getDueDate)
                .thenComparing(MaintenanceRecord::getMachineCode, Comparator.nullsLast(Comparator.naturalOrder()));
        Map<Long, List<MaintenanceRecord>> out = new HashMap<>();
        byPerson.forEach((id, recs) -> out.put(id, recs.stream().sorted(order).toList()));
        return out;
    }

    /** records ที่เรียงตามแผนกแล้ว → แผนก → รายการ (คงลำดับเดิม) */
    private Map<String, List<MaintenanceRecord>> groupByDepartment(List<MaintenanceRecord> records, Map<Long, String> depts) {
        Map<String, List<MaintenanceRecord>> out = new LinkedHashMap<>();
        records.forEach(r -> out.computeIfAbsent(departmentOf(r, depts), k -> new ArrayList<>()).add(r));
        return out;
    }

    // ======================================================================
    // Content builders
    // ======================================================================

    private String buildEmailContent(List<MaintenanceRecord> records, LocalDate today,
                                     Map<Long, String> responsible, Map<Long, String> depts) {
        StringBuilder html = new StringBuilder();
        html.append("<html><body>")
                .append("<h2>Maintenance Due Date Reminder</h2>")
                .append("<p>The following maintenance tasks are due within the next ").append(DUE_WITHIN_DAYS).append(" days:</p>");

        // records เรียงตามแผนกมาแล้ว → แยกเป็นตารางละแผนก
        groupByDepartment(records, depts).forEach((dept, list) -> {
            html.append("<h3 style='margin-bottom: 6px;'>🏢 ").append(escapeHtml(dept))
                    .append(" (").append(list.size()).append(")</h3>")
                    .append("<table border='1' cellpadding='10' cellspacing='0' style='border-collapse: collapse;'>")
                    .append("<thead><tr style='background-color: #f2f2f2;'>")
                    .append("<th>Machine Code</th><th>Machine Name</th><th>Responsible Person</th><th>Due Date</th><th>Days Remaining</th>")
                    .append("</tr></thead><tbody>");
            for (MaintenanceRecord r : list) {
                DueStatus st = dueStatus(r.getDueDate(), today);
                html.append("<tr>")
                        .append("<td>").append(escapeHtml(r.getMachineCode())).append("</td>")
                        .append("<td>").append(escapeHtml(r.getMachineName())).append("</td>")
                        .append("<td>").append(escapeHtml(responsibleOf(r, responsible))).append("</td>")
                        .append("<td>").append(r.getDueDate().format(FMT)).append("</td>")
                        .append("<td>").append(st.emoji()).append(' ').append(escapeHtml(st.label())).append("</td>")
                        .append("</tr>");
            }
            html.append("</tbody></table>");
        });

        html.append("<br>")
                .append("<p><strong>Note:</strong>")
                .append(" 🔴 Overdue or due within ").append(RED_WITHIN_DAYS).append(" days &nbsp;")
                .append(" 🟡 Due within ").append(YELLOW_WITHIN_DAYS).append(" days &nbsp;")
                .append(" 🟢 Due within ").append(DUE_WITHIN_DAYS).append(" days</p>")
                .append("<p>Please ensure these maintenance tasks are completed on time.</p>")
                .append("</body></html>");
        return html.toString();
    }

    private String buildLarkCard(List<MaintenanceRecord> records, Role role,
                                 int page, int totalPages, int totalCount, LocalDate today,
                                 Map<Long, String> responsible, Map<Long, String> depts,
                                 Map<String, Long> deptCounts) {

        String title = totalPages > 1
                ? role.cardTitle + " (" + page + "/" + totalPages + ")"
                : role.cardTitle;

        String summary = "📅 วันที่: " + today.format(FMT) + " | 🔔 รายการที่ต้องดำเนินการ " + totalCount + " รายการ"
                + " | 🏢 " + deptCounts.size() + " แผนก";

        // records เรียงตามแผนกมาแล้ว → ใส่หัวแผนกทุกครั้งที่แผนกเปลี่ยน (รวมต้นการ์ดหน้าถัดไป)
        List<String> rows = new ArrayList<>();
        String currentDept = null;
        for (MaintenanceRecord r : records) {
            String dept = departmentOf(r, depts);
            if (!dept.equals(currentDept)) {
                currentDept = dept;
                rows.add(markdownElement("**🏢 " + dept + "** (" + deptCounts.getOrDefault(dept, 0L) + " รายการ)"));
            }
            DueStatus st = dueStatus(r.getDueDate(), today);
            String content = "**" + nullToDash(r.getMachineCode()) + " - " + nullToDash(r.getMachineName()) + "**\n"
                    + "👤 ผู้รับผิดชอบ: " + responsibleOf(r, responsible) + "\n"
                    + "<font color='" + st.color() + "'>Due: " + r.getDueDate().format(FMT) + " (" + st.label() + ")</font>";
            rows.add("{\"tag\":\"column_set\",\"flex_mode\":\"none\",\"background_style\":\"grey\","
                    + "\"columns\":[{\"tag\":\"column\",\"width\":\"weighted\",\"weight\":1,"
                    + "\"elements\":[" + markdownElement(content) + "]}]}");
        }

        String legend = "<font color='red'>🔴 Overdue/≤" + RED_WITHIN_DAYS + "วัน</font>  "
                + "<font color='yellow'>🟡 ≤" + YELLOW_WITHIN_DAYS + "วัน</font>  "
                + "<font color='green'>🟢 ≤" + DUE_WITHIN_DAYS + "วัน</font>";

        return "{"
                + "\"config\":{\"wide_screen_mode\":true},"
                + "\"header\":{\"title\":{\"tag\":\"plain_text\",\"content\":\"" + escapeJson(title) + "\"},\"template\":\"green\"},"
                + "\"elements\":["
                + markdownElement(summary) + ","
                + "{\"tag\":\"hr\"},"
                + String.join(",", rows) + ","
                + "{\"tag\":\"hr\"},"
                + markdownElement(legend)
                + "]}";
    }

    private String markdownElement(String content) {
        return "{\"tag\":\"markdown\",\"content\":\"" + escapeJson(content) + "\"}";
    }

    private record DueStatus(String color, String emoji, String label) {}

    private DueStatus dueStatus(LocalDate dueDate, LocalDate today) {
        long daysLeft = ChronoUnit.DAYS.between(today, dueDate);
        if (daysLeft < 0) return new DueStatus("red", "🔴", "เลยกำหนดมา " + Math.abs(daysLeft) + " วัน");

        String label = daysLeft == 0 ? "ครบกำหนดวันนี้" : "อีก " + daysLeft + " วัน";
        if (daysLeft <= RED_WITHIN_DAYS) return new DueStatus("red", "🔴", label);
        if (daysLeft <= YELLOW_WITHIN_DAYS) return new DueStatus("yellow", "🟡", label);
        return new DueStatus("green", "🟢", label);
    }

    // ======================================================================
    // Retry / error helpers
    // ======================================================================

    private RetryBackoffSpec retrySpec(String what) {
        return Retry.backoff(MAX_RETRIES, Duration.ofSeconds(2))
                .maxBackoff(Duration.ofSeconds(10))
                .filter(this::isRetryable)
                .doBeforeRetry(s -> log.warn("[M-RETRY] {} attempt={}/{} cause={}",
                        what, s.totalRetries() + 1, MAX_RETRIES, s.failure().getMessage()));
    }

    private boolean isRetryable(Throwable e) {
        if (e instanceof EmailService.EmailSendException ex) return ex.isRetryable();
        return !(e instanceof IllegalArgumentException);
    }

    private String rootMessage(Throwable e) {
        Throwable t = (Exceptions.isRetryExhausted(e) && e.getCause() != null) ? e.getCause() : e;
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private static final class SendStats {
        final AtomicInteger emailOk = new AtomicInteger();
        final AtomicInteger emailFail = new AtomicInteger();
        final AtomicInteger emailSkip = new AtomicInteger();
        final AtomicInteger larkOk = new AtomicInteger();
        final AtomicInteger larkFail = new AtomicInteger();
        final AtomicInteger larkSkip = new AtomicInteger();
    }

    // ======================================================================
    // Utils
    // ======================================================================

    /** ขึ้นต้นด้วย "maintenance" เพื่อไม่ชนกับ key ของ Calibration */
    private String idempotencyKey(LocalDate date, Role role, Long memberId, int page) {
        String raw = "maintenance|" + date + "|" + role + "|" + memberId + "|" + page;
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static <T> List<List<T>> partition(List<T> list, int size) {
        List<List<T>> pages = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) {
            pages.add(list.subList(i, Math.min(i + size, list.size())));
        }
        return pages;
    }

    private String nullToDash(String value) {
        return (value == null || value.isBlank()) ? "-" : value;
    }

    private String escapeJson(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private String escapeHtml(String text) {
        if (text == null) return "-";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private String toInternationalFormat(String raw) {
        if (raw == null) return null;

        String first = Arrays.stream(raw.split("[,;/]"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .findFirst()
                .orElse(null);
        if (first == null) return null;

        String s = first.replaceAll("[\\s\\-().]", "");
        if (s.startsWith("00")) s = "+" + s.substring(2);
        else if (s.startsWith("0")) s = "+66" + s.substring(1);
        else if (s.startsWith("66")) s = "+" + s;

        return s.matches("\\+?\\d{8,15}") ? s : null;
    }

    private String mobileKey(String e164) {
        return e164 == null ? null : e164.replaceAll("\\D", "");
    }

    private enum Role {
        RESPONSIBLE_SUPERVISOR("Maintenance Reminder"),
        MANAGER("Maintenance Reminder (Manager)"),
        DEPARTMENT_ADMIN("Maintenance Reminder (Department Admin)"),
        ADMIN("Maintenance Reminder (Admin)");

        private final String cardTitle;

        Role(String cardTitle) {
            this.cardTitle = cardTitle;
        }
    }
}