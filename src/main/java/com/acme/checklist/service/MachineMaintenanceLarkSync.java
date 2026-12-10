package com.acme.checklist.service;

import com.acme.checklist.entity.Department;
import com.acme.checklist.entity.Machine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * ซิงก์ "เครื่องที่อยู่ระหว่างซ่อม" ไปตาราง Lark Bitable
 *
 *  - machine_status = UNDER MAINTENANCE  → เพิ่ม / อัปเดตแถวใน Lark
 *  - สถานะอื่น / เครื่องถูกลบ             → ลบแถวนั้นออกจาก Lark ทันที
 *
 * เรียก {@link #syncMachine(Long)} หลังจุดที่เปลี่ยน machine_status (MachineService, ChecklistService)
 * และมี {@link #reconcile(boolean)} ทุก 30 นาที + ตอนเริ่มระบบ เป็นตาข่ายกันพลาด
 * (เช่น Lark ล่มตอนบันทึก หรือมีโค้ดจุดอื่นเปลี่ยนสถานะโดยไม่ได้เรียก sync)
 *
 * ตารางใน Lark ต้องมีคอลัมน์ key "app id" (ข้อความ) — ถ้าไม่มี จะใช้ "รหัสเครื่องจักร" แทน
 * คอลัมน์อื่นส่งเฉพาะที่มีอยู่จริงในตาราง (อ่านรายชื่อคอลัมน์จาก Lark) และแปลงค่าตามชนิดคอลัมน์
 * Lark ล่ม / error → log แล้วข้าม ไม่ทำให้การบันทึกเครื่องล้ม
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MachineMaintenanceLarkSync {

    private final LarkService larkService;
    private final R2dbcEntityTemplate template;

    /** base ของตาราง (ส่วน /base/{token} ใน URL) */
    @Value("${lark.maintenance.base-app-token:BzyAbfBZgaVI6PsUEYAl9aMjgyb}")
    private String baseToken;

    /** ?table=... ใน URL */
    @Value("${lark.maintenance.table-id:tblveHZI0gKnyZ8N}")
    private String tableId;

    /**
     * ค่าเริ่มต้น = ปิด → รันในเครื่อง local จะไม่ไปแตะตาราง Lark จริง
     * เปิดเฉพาะ server จริง: lark.maintenance.enabled=true (เช่นใน application-prod.yml)
     * สำคัญ: reconcile จะ "ลบ" แถวที่ไม่มีในฐานข้อมูลที่แอปต่ออยู่ → ถ้าเปิดบน local ที่ใช้ฐานคนละชุด
     *        แถวของ production อาจถูกลบ
     */
    @Value("${lark.maintenance.enabled:false}")
    private boolean enabled;

    private static final ZoneId ZONE = ZoneId.of("Asia/Bangkok");
    private static final Duration LARK_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration FIELD_CACHE_TTL = Duration.ofMinutes(10);

    /** ค่า machine_status ของ "อยู่ระหว่างซ่อม" (เทียบแบบ normalize: ตัวใหญ่, ช่องว่าง/ขีด → _) */
    private static final String UNDER_MAINTENANCE = "UNDER_MAINTENANCE";

    // ── ชื่อคอลัมน์ในตาราง Lark ──────────────────────────────────────────────
    private static final String F_APP_ID       = "app id";
    private static final String F_CODE         = "รหัสเครื่องจักร";
    private static final String F_NAME         = "ชื่อเครื่องจักร";
    private static final String F_GROUP        = "กลุ่ม";
    private static final String F_TYPE         = "ประเภท";
    private static final String F_BU           = "หน่วยธุรกิจ";
    private static final String F_REGISTERED   = "วันที่ลงทะเบียน";
    private static final String F_DEPARTMENT   = "แผนก";
    private static final String F_RESPONSIBLE  = "ผู้รับผิดชอบ";
    private static final String F_STATUS       = "สถานะเครื่องจักร";
    private static final String F_CHECK_STATUS = "สถานะการตรวจสอบ";
    private static final String F_BRAND        = "แบรนด์";
    private static final String F_MODEL        = "รุ่น";
    private static final String F_SERIAL       = "หมายเลขซีเรียล";
    private static final String F_NOTE         = "หมายเหตุ";
    private static final String F_SINCE        = "วันที่เข้าซ่อม";   // ใส่ตอนเพิ่มแถวครั้งแรกเท่านั้น
    private static final String F_UPDATED      = "อัปเดตล่าสุด";

    // Bitable field types
    private static final int T_TEXT = 1, T_NUMBER = 2, T_SINGLE_SELECT = 3, T_DATE = 5;

    private volatile Map<String, Integer> fieldCache;
    private volatile Instant fieldCacheAt = Instant.EPOCH;

    // ======================================================================
    // Public API
    // ======================================================================

    /** ซิงก์เครื่องตาม id ปัจจุบันในฐานข้อมูล (ไม่พบเครื่อง = ถูกลบ → ลบจาก Lark) — ไม่ throw */
    public Mono<Void> syncMachine(Long machineId) {
        if (!enabled || machineId == null) return Mono.empty();
        return template.selectOne(Query.query(Criteria.where("id").is(machineId)), Machine.class)
                .flatMap(this::sync)
                .switchIfEmpty(Mono.defer(() -> remove(machineId, null)))
                .onErrorResume(e -> {
                    log.error("[LARK-MAINT] sync machineId={} failed (reconcile will retry): {}", machineId, e.getMessage());
                    return Mono.empty();
                });
    }

    /** เครื่องถูกลบแล้ว → ลบแถวออกจาก Lark — ไม่ throw */
    public Mono<Void> removeMachines(Collection<Machine> deleted) {
        if (!enabled || deleted == null || deleted.isEmpty()) return Mono.empty();
        return Flux.fromIterable(deleted)
                .concatMap(m -> remove(m.getId(), m.getMachineCode()))
                .then();
    }

    /**
     * ตาข่ายกันพลาด ทุก 30 นาที — อ่านอย่างเดียว ถ้าตรงกันอยู่แล้วจะไม่เขียนอะไรลง Lark
     * เขียนเฉพาะ: เพิ่มเครื่องที่ขาด / ลบแถวที่ไม่ควรอยู่ (กรณีบันทึกตอน Lark ล่ม หรือเปลี่ยนสถานะจากจุดอื่น)
     */
    @Scheduled(cron = "0 */30 * * * *", zone = "Asia/Bangkok")
    @SchedulerLock(name = "LARK_MAINTENANCE_RECONCILE", lockAtLeastFor = "PT1M", lockAtMostFor = "PT20M")
    public void reconcileScheduled() {
        reconcile(false).subscribe();
    }

    /** ตอนเริ่มระบบ: ดันเครื่องที่ซ่อมอยู่แล้วขึ้น Lark (ครั้งแรก) + เก็บกวาดแถวค้าง */
    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        if (!enabled) {
            log.info("[LARK-MAINT] disabled (lark.maintenance.enabled=false) — no sync to Lark table {}", tableId);
            return;
        }
        log.info("[LARK-MAINT] enabled — syncing UNDER MAINTENANCE machines to Lark table {}", tableId);
        // ครั้งเดียวต่อการ deploy: อัปเดตทุกแถว → คอลัมน์ที่เพิ่มใหม่ / ข้อมูลที่ค้างเก่าถูกเติมให้ครบ
        reconcile(true).delaySubscription(Duration.ofSeconds(30)).subscribe();
    }

    /**
     * @param refreshExisting true = อัปเดตแถวที่มีอยู่แล้วด้วย (ตอนเริ่มระบบ)
     *                        false = แตะเฉพาะแถวที่ขาด / เกิน (รอบทุก 30 นาที)
     */
    public Mono<Void> reconcile(boolean refreshExisting) {
        if (!enabled) return Mono.empty();
        long started = System.currentTimeMillis();

        Mono<List<Machine>> repairing = template.select(Query.empty(), Machine.class)
                .filter(this::isUnderMaintenance)
                .collectList();

        return Mono.zip(repairing, fields().flatMap(f -> blocking(() -> larkService.listRecordKeys(baseToken, tableId, keyField(f)))))
                .flatMap(t -> {
                    List<Machine> machines = t.getT1();
                    Map<String, String> keyByRecord = t.getT2();
                    Set<String> wanted = machines.stream().map(this::keyOf).collect(Collectors.toSet());

                    // แถวใน Lark ที่ไม่ควรอยู่ (เครื่องไม่ได้ซ่อมแล้ว / ถูกลบ / key ว่าง) + แถวซ้ำ
                    Set<String> seen = new HashSet<>();
                    List<String> toDelete = new ArrayList<>();
                    keyByRecord.forEach((recordId, key) -> {
                        if (!StringUtils.hasText(key) || !wanted.contains(key) || !seen.add(key)) toDelete.add(recordId);
                    });

                    return Flux.fromIterable(toDelete)
                            .concatMap(id -> blocking(() -> { larkService.deleteRecord(baseToken, tableId, id); return id; })
                                    .onErrorResume(e -> { log.warn("[LARK-MAINT] reconcile delete {} failed: {}", id, e.getMessage()); return Mono.empty(); }))
                            .count()
                            // เพิ่มเฉพาะเครื่องที่ยังไม่มีแถวใน Lark — แถวที่มีอยู่แล้วไม่แตะ
                            // (อัปเดตแถวเกิดเฉพาะตอนบันทึกเครื่องจริง ผ่าน syncMachine)
                            .flatMap(deleted -> {
                                Set<String> existing = new HashSet<>(keyByRecord.values());
                                List<Machine> missing = machines.stream()
                                        .filter(m -> refreshExisting || !existing.contains(keyOf(m)))
                                        .toList();
                                return Flux.fromIterable(missing)
                                        .concatMap(m -> upsert(m).thenReturn(1)
                                                .onErrorResume(e -> { log.warn("[LARK-MAINT] reconcile add {} failed: {}", m.getMachineCode(), e.getMessage()); return Mono.empty(); }))
                                        .count()
                                        .doOnNext(added -> {
                                            if (added > 0 || deleted > 0) {
                                                log.info("[LARK-MAINT] reconcile done in {} ms — under maintenance={}, added/updated={}, removed={}",
                                                        System.currentTimeMillis() - started, machines.size(), added, deleted);
                                            } else {
                                                log.debug("[LARK-MAINT] reconcile: Lark table already in sync ({} machines)", machines.size());
                                            }
                                        });
                            });
                })
                .then()
                .onErrorResume(e -> {
                    log.error("[LARK-MAINT] reconcile failed: {}", e.getMessage(), e);
                    return Mono.empty();
                });
    }

    // ======================================================================
    // Core
    // ======================================================================

    private Mono<Void> sync(Machine m) {
        return isUnderMaintenance(m) ? upsert(m) : remove(m.getId(), m.getMachineCode());
    }

    private Mono<Void> upsert(Machine m) {
        return Mono.zip(fields(), departmentLabel(m.getDepartment()))
                .flatMap(t -> {
                    Map<String, Integer> types = t.getT1();
                    String keyField = keyField(types);
                    String key      = keyOf(m, keyField);

                    Map<String, Object> values = new LinkedHashMap<>();
                    values.put(F_APP_ID,       String.valueOf(m.getId()));
                    values.put(F_CODE,         m.getMachineCode());
                    values.put(F_NAME,         m.getMachineName());
                    values.put(F_GROUP,        m.getMachineGroupId());   // รหัส (เหมือนตารางเครื่องจักรหลัก)
                    values.put(F_TYPE,         m.getMachineTypeId());
                    values.put(F_BU,           m.getBusinessUnit());
                    values.put(F_DEPARTMENT,   t.getT2());
                    values.put(F_REGISTERED,   m.getRegisterDate());
                    values.put(F_RESPONSIBLE,  m.getResponsiblePersonName());
                    values.put(F_STATUS,       m.getMachineStatus());
                    values.put(F_CHECK_STATUS, m.getCheckStatus());
                    values.put(F_BRAND,        m.getBrand());
                    values.put(F_MODEL,        m.getModel());
                    values.put(F_SERIAL,       m.getSerialNumber());
                    values.put(F_NOTE,         m.getNote());
                    values.put(F_UPDATED,      Instant.now());

                    return blocking(() -> {
                        List<String> ids = larkService.findRecordIds(baseToken, tableId, keyField, key);
                        if (ids.isEmpty()) {
                            Map<String, Object> create = new LinkedHashMap<>(values);
                            create.put(F_SINCE, Instant.now());
                            larkService.createRecord(baseToken, tableId, toLarkFields(create, types));
                            log.info("[LARK-MAINT] + added machine {} (id={})", m.getMachineCode(), m.getId());
                        } else {
                            larkService.updateRecord(baseToken, tableId, ids.get(0), toLarkFields(values, types));
                            // แถวซ้ำ (เช่น บันทึกพร้อมกัน 2 ครั้ง) → เก็บแถวแรก ลบที่เหลือ
                            for (String dup : ids.subList(1, ids.size())) larkService.deleteRecord(baseToken, tableId, dup);
                            log.info("[LARK-MAINT] ~ updated machine {} (id={})", m.getMachineCode(), m.getId());
                        }
                        return Boolean.TRUE;
                    });
                })
                .then();
    }

    private Mono<Void> remove(Long machineId, String machineCode) {
        return fields().flatMap(types -> {
            String keyField = keyField(types);
            String key = F_APP_ID.equals(keyField) ? (machineId != null ? String.valueOf(machineId) : null) : machineCode;
            if (!StringUtils.hasText(key)) return Mono.<Void>empty();

            return blocking(() -> {
                List<String> ids = larkService.findRecordIds(baseToken, tableId, keyField, key);
                for (String id : ids) larkService.deleteRecord(baseToken, tableId, id);
                if (!ids.isEmpty()) log.info("[LARK-MAINT] - removed machine {} (id={}) rows={}", machineCode, machineId, ids.size());
                return Boolean.TRUE;
            }).then();
        });
    }

    // ======================================================================
    // Fields / values
    // ======================================================================

    /** รายชื่อคอลัมน์ในตาราง (cache 10 นาที) */
    private Mono<Map<String, Integer>> fields() {
        Map<String, Integer> cached = fieldCache;
        if (cached != null && Instant.now().isBefore(fieldCacheAt.plus(FIELD_CACHE_TTL))) return Mono.just(cached);
        return blocking(() -> larkService.listFieldTypes(baseToken, tableId))
                .doOnNext(f -> {
                    fieldCache = f;
                    fieldCacheAt = Instant.now();
                    if (!f.containsKey(F_APP_ID)) {
                        log.warn("[LARK-MAINT] table has no '{}' column — using '{}' as key (add a text column '{}' for exact matching)",
                                F_APP_ID, F_CODE, F_APP_ID);
                    }
                });
    }

    private String keyField(Map<String, Integer> types) {
        if (types.containsKey(F_APP_ID)) return F_APP_ID;
        if (types.containsKey(F_CODE))   return F_CODE;
        throw new IllegalStateException("Lark table " + tableId + " needs a column '" + F_APP_ID + "' or '" + F_CODE + "'");
    }

    private String keyOf(Machine m) {
        Map<String, Integer> f = fieldCache;
        return keyOf(m, f != null ? keyField(f) : F_APP_ID);
    }

    private String keyOf(Machine m, String keyField) {
        return F_APP_ID.equals(keyField) ? String.valueOf(m.getId()) : m.getMachineCode();
    }

    /** ส่งเฉพาะคอลัมน์ที่มีในตาราง และแปลงค่าให้ตรงชนิดคอลัมน์ (ข้อความ / ตัวเลข / วันที่) */
    private Map<String, Object> toLarkFields(Map<String, Object> values, Map<String, Integer> types) {
        Map<String, Object> out = new LinkedHashMap<>();
        values.forEach((name, value) -> {
            Integer type = types.get(name);
            if (type == null) return;   // ตารางไม่มีคอลัมน์นี้ → ข้าม
            Object converted = convert(value, type);
            if (converted != null) out.put(name, converted);
            else if (type == T_TEXT) out.put(name, "");   // ล้างค่าข้อความเดิม
        });
        return out;
    }

    private Object convert(Object value, int type) {
        if (value == null) return null;
        switch (type) {
            case T_DATE -> {
                if (value instanceof Instant i)       return i.toEpochMilli();
                if (value instanceof LocalDate d)     return d.atStartOfDay(ZONE).toInstant().toEpochMilli();
                if (value instanceof LocalDateTime d) return d.atZone(ZONE).toInstant().toEpochMilli();
                if (value instanceof Number n)        return n.longValue();
                return null;
            }
            case T_NUMBER -> {
                if (value instanceof Number n) return n;
                try { return Double.parseDouble(String.valueOf(value).trim()); } catch (NumberFormatException e) { return null; }
            }
            default -> {   // ข้อความ, ตัวเลือก, อื่น ๆ
                if (value instanceof Instant i) return i.atZone(ZONE).toLocalDateTime().withNano(0).toString().replace('T', ' ');
                String s = String.valueOf(value).trim();
                return s.isEmpty() && type == T_SINGLE_SELECT ? null : s;
            }
        }
    }

    private boolean isUnderMaintenance(Machine m) {
        return m != null && UNDER_MAINTENANCE.equals(normalize(m.getMachineStatus()));
    }

    private static String normalize(String status) {
        return status == null ? "" : status.trim().toUpperCase(Locale.ROOT).replaceAll("[\\s\\-]+", "_");
    }

    /** "ชื่อแผนก - division" แบบเดียวกับหน้าเครื่องจักร; หาไม่เจอ → รหัสแผนก */
    private Mono<String> departmentLabel(String code) {
        if (!StringUtils.hasText(code)) return Mono.just("");
        return template.selectOne(Query.query(Criteria.where("department_code").is(code)), Department.class)
                .map(d -> {
                    String name = StringUtils.hasText(d.getDepartment()) ? d.getDepartment().trim() : code;
                    return StringUtils.hasText(d.getDivision()) ? name + " - " + d.getDivision().trim() : name;
                })
                .defaultIfEmpty(code)
                .onErrorReturn(code);
    }

    // ======================================================================
    // Utils
    // ======================================================================

    @FunctionalInterface
    private interface LarkCall<T> { T call() throws Exception; }

    /** Lark SDK เป็น blocking → รันบน boundedElastic + timeout */
    private <T> Mono<T> blocking(LarkCall<T> call) {
        return Mono.fromCallable(call::call)
                .subscribeOn(Schedulers.boundedElastic())
                .timeout(LARK_TIMEOUT);
    }
}