package com.acme.checklist.service;

import com.acme.checklist.entity.*;
import com.acme.checklist.entity.enums.MachineStatus;
import com.acme.checklist.exception.ThrowException;
import com.acme.checklist.payload.ApiResponse;
import com.acme.checklist.payload.ListResponse;
import com.acme.checklist.payload.MemberPrincipal;
import com.acme.checklist.payload.PagedResponse;
import com.acme.checklist.payload.audit.AuditMemberDTO;
import com.acme.checklist.payload.calibration.CalibrationDTO;
import com.acme.checklist.payload.calibration.CalibrationResponseDTO;
import com.acme.checklist.payload.machine.FilterOptionsDTO;
import com.acme.checklist.payload.machine.MachineDTO;
import com.acme.checklist.payload.machine.MachineListDTO;
import com.acme.checklist.payload.machine.MachineResponseDTO;
import com.acme.checklist.payload.machine.MachineSummaryDTO;
import com.acme.checklist.payload.machine.ReviewItemDTO;
import com.acme.checklist.payload.machine.ReviewPageDTO;
import com.acme.checklist.payload.machine.ReviewSummaryDTO;
import com.acme.checklist.payload.maintenance.MaintenanceDTO;
import com.acme.checklist.payload.maintenance.MaintenanceResponseDTO;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.r2dbc.core.R2dbcEntityTemplate;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.query.Update;
import org.springframework.data.relational.core.sql.SqlIdentifier;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class MachineService {

    private final R2dbcEntityTemplate template;
    private final CommonService commonService;
    private final KpiService kpiService;
    private final LarkService larkService;
    private final TransactionalOperator tx;
    private final MachineMaintenanceLarkSync maintenanceLarkSync;

    private static final List<String> ACTIVE_STATUSES = MachineStatus.activeDbValues();

    private boolean isNonActiveStatus(String status) {
        return status != null && !ACTIVE_STATUSES.contains(status);
    }

    private String nullSafe(String value) {
        return value != null ? value : "-";
    }

    private static String toDeptPrefix(String deptCode) {
        if (deptCode == null || deptCode.isBlank()) return null;
        if (deptCode.length() <= 1) return deptCode + "%";
        return deptCode.substring(0, deptCode.length() - 1) + "%";
    }

    private Mono<String> resolveDepartmentCodeByMemberId(Long memberId) {
        return template.selectOne(
                        Query.query(Criteria.where("id").is(memberId)),
                        Member.class)
                .map(Member::getDepartmentId)
                .defaultIfEmpty("");
    }

    // =========================================================================
    //  CREATE
    // =========================================================================

    public Mono<ApiResponse<Map<String, Object>>> create(MachineDTO dto) {
        dto.setId(null);
        return ensureRegisterNotRejected(dto.getRegisterId())
                .then(Mono.defer(() -> validateData(dto, false)))
                .flatMap(validateDTO -> resolveDepartmentFields(validateDTO)
                        .flatMap(resolvedDTO -> {
                            Machine machine = buildFromDTO(resolvedDTO);
                            // save เครื่อง + related records + history ใน transaction เดียว (Lark อยู่นอก tx)
                            return commonService.save(machine, Machine.class)
                                    .flatMap(savedMachine -> createRelatedRecords(savedMachine, resolvedDTO)
                                            .then(Mono.just(savedMachine)))
                                    .as(tx::transactional)
                                    // สถานะ UNDER MAINTENANCE → เพิ่มลงตาราง Lark (error ไม่ทำให้การสร้างล้ม)
                                    .flatMap(savedMachine -> maintenanceLarkSync.syncMachine(savedMachine.getId())
                                            .thenReturn(savedMachine))
                                    .flatMap(savedMachine ->
                                            notifyAdminsNewMachine(savedMachine)
                                                    .onErrorResume(e -> {
                                                        log.warn("Lark notify failed (non-blocking): {}", e.getMessage());
                                                        return Mono.empty();
                                                    })
                                                    .thenReturn(savedMachine))
                                    .map(savedMachine -> {
                                        Map<String, Object> result = new HashMap<>();
                                        result.put("id",          savedMachine.getId());
                                        result.put("machineCode", savedMachine.getMachineCode());
                                        return ApiResponse.<Map<String, Object>>success("MS001", result);
                                    });
                        }))
                .onErrorResume(ThrowException.class, e -> {
                    log.warn("Business validation failed during machine create: {}", e.getMessage());
                    return Mono.just(ApiResponse.<Map<String, Object>>error(e.getCode(), e.getMessage()));
                })
                .onErrorResume(e -> {
                    log.error("Unexpected error during machine create", e);
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    if (e instanceof NullPointerException) msg = "ข้อมูลบางส่วนเป็น null กรุณาตรวจสอบข้อมูล";
                    return Mono.just(ApiResponse.<Map<String, Object>>error("MS002", msg));
                });
    }

    /** กันการสร้างเครื่องจักรจากรายการลงทะเบียนที่ถูก reject แล้ว */
    private Mono<Void> ensureRegisterNotRejected(Object registerId) {
        if (registerId == null) return Mono.empty();
        return template.selectOne(
                        Query.query(Criteria.where("id").is(registerId)),
                        RegisterRequest.class)
                .filter(reg -> RegisterService.STATUS_REJECT.equals(reg.getStatus()))
                .flatMap(reg -> Mono.<Void>error(
                        new ThrowException("MS022", "Register has been rejected and cannot be processed")))
                .then();
    }

    private Mono<Void> createRelatedRecords(Machine machine, MachineDTO dto) {
        List<Mono<Void>> tasks = new ArrayList<>();
        if (dto.getCalibration() != null && dto.getCalibration().getDueDate() != null)
            tasks.add(createCalibrationRecord(machine, dto.getCalibration()));
        if (dto.getMaintenanceList() != null && !dto.getMaintenanceList().isEmpty())
            tasks.add(createMaintenanceRecords(machine, dto.getMaintenanceList()).then());

        tasks.add(syncResponsibleHistory(
                machine.getMachineCode(),
                machine.getResponsiblePersonId(),
                !isNonActiveStatus(machine.getMachineStatus())));

        return Mono.when(tasks);
    }

    // =========================================================================
    //  RESPONSIBLE HISTORY
    // =========================================================================

    /**
     * ให้ responsible_history แถวที่เปิดอยู่ (effective_to IS NULL) ตรงกับสถานะปัจจุบันของเครื่องเสมอ
     * - active + มีผู้รับผิดชอบ → ต้องมีแถวเปิดของคนนั้น 1 แถว
     * - non-active หรือไม่มีผู้รับผิดชอบ → ต้องไม่มีแถวเปิด
     * แถวเปิดที่เริ่มวันนี้แล้วถูกเปลี่ยนวันนี้ → ลบทิ้ง (กัน effective_to < effective_from)
     * เรียกซ้ำได้ (idempotent) จึงซ่อมเครื่องเก่า / เครื่องที่ history หลุดไปได้เองเมื่อถูกบันทึกครั้งถัดไป
     */
    private Mono<Void> syncResponsibleHistory(String machineCode, Long personId, boolean active) {
        LocalDate today   = LocalDate.now();
        Criteria  openRow = Criteria.where("machine_code").is(machineCode).and("effective_to").isNull();

        return template.select(Query.query(openRow), ResponsibleHistory.class)
                .collectList()
                .flatMap(openRows -> {
                    boolean wantOpen = active && personId != null;

                    // ถูกต้องอยู่แล้ว: มีแถวเปิดแถวเดียว และเป็นคนเดียวกัน
                    if (wantOpen && openRows.size() == 1
                            && personId.equals(openRows.get(0).getResponsiblePersonId()))
                        return Mono.<Void>empty();

                    Mono<Void> close = Mono.empty();
                    if (!openRows.isEmpty()) {
                        // แถวที่เปิดวันนี้ → ลบ, แถวที่เปิดก่อนวันนี้ → ปิดที่เมื่อวาน
                        Mono<Void> deleteToday = template.delete(
                                Query.query(Criteria.where("machine_code").is(machineCode)
                                        .and("effective_to").isNull()
                                        .and("effective_from").greaterThanOrEquals(today)),
                                ResponsibleHistory.class).then();
                        Mono<Void> closeOlder = template.update(
                                Query.query(Criteria.where("machine_code").is(machineCode)
                                        .and("effective_to").isNull()
                                        .and("effective_from").lessThan(today)),
                                Update.update("effective_to", today.minusDays(1)),
                                ResponsibleHistory.class).then();
                        close = deleteToday.then(closeOlder);
                    }

                    Mono<Void> insert = !wantOpen ? Mono.empty()
                            : template.insert(ResponsibleHistory.builder()
                            .machineCode(machineCode)
                            .responsiblePersonId(personId)
                            .effectiveFrom(today)
                            .effectiveTo(null)
                            .build()).then();

                    return close.then(insert);
                })
                .doOnSuccess(v -> log.debug("Synced responsible_history machine={} person={} active={}",
                        machineCode, personId, active));
    }

    private Mono<Void> createCalibrationRecord(Machine machine, CalibrationDTO dto) {
        CalibrationRecord cal = new CalibrationRecord();
        cal.setMachineCode(machine.getMachineCode());
        cal.setMachineName(machine.getMachineName());
        cal.setYears(String.valueOf(dto.getDueDate().getYear()));
        cal.setDueDate(dto.getDueDate());
        cal.setStartDate(dto.getStartDate());
        cal.setCertificateDate(dto.getCertificateDate());
        cal.setMpe(dto.getMpe());
        cal.setInternalMpe(dto.getInternalMpe());
        cal.setMaxRepeatability(dto.getMaxRepeatability());
        cal.setResolution(dto.getResolution());
        cal.setMinCapacity(dto.getMinCapacity());
        cal.setMaxCapacity(dto.getMaxCapacity());
        cal.setMpeRefer(dto.getMpeRefer());
        cal.setReferStandard(dto.getReferStandard());
        cal.setCalibrationBy(dto.getCalibrationBy());
        cal.setResult(dto.getResult());
        cal.setCorrectionFactor(dto.getCorrectionFactor());
        cal.setMeasurementRange(dto.getMeasurementRange());
        cal.setRemark(dto.getRemark());
        cal.setAttachment(dto.getAttachment());
        cal.setIsCanceled(false);
        return commonService.save(cal, CalibrationRecord.class).then();
    }

    private Mono<Void> createMaintenanceRecords(Machine machine, List<MaintenanceDTO> list) {
        if (list == null || list.isEmpty()) return Mono.empty();
        return Flux.fromIterable(list)
                .flatMap(dto -> {
                    MaintenanceRecord r = new MaintenanceRecord();
                    r.setMachineCode(machine.getMachineCode());
                    r.setMachineName(machine.getMachineName());
                    r.setRound(dto.getRound());
                    r.setYears(dto.getYears());
                    r.setDueDate(dto.getDueDate());
                    r.setPlanDate(dto.getPlanDate());
                    r.setActualDate(dto.getActualDate());
                    r.setStatus(dto.getStatus() != null ? dto.getStatus() : "On Time");
                    r.setMaintenanceBy(dto.getMaintenanceBy());
                    r.setNote(dto.getNote());
                    r.setAttachment(dto.getAttachment());
                    return commonService.save(r, MaintenanceRecord.class);
                }).then();
    }

    // =========================================================================
    //  UPDATE
    // =========================================================================

    public Mono<ApiResponse<Void>> update(MachineDTO machineDTO) {
        return validateData(machineDTO, true)
                .flatMap(v -> template.selectOne(
                                Query.query(Criteria.where("id").is(v.getId())),
                                Machine.class)
                        .switchIfEmpty(Mono.error(new ThrowException("MS004", "Machine not found with id: " + v.getId())))
                        .flatMap(existing -> {
                            Long    oldPersonId   = existing.getResponsiblePersonId();
                            Long    newPersonId   = v.getResponsiblePersonId();
                            String  newStatus     = v.getMachineStatus();
                            boolean nonActive     = isNonActiveStatus(newStatus);
                            boolean personChanged = newPersonId != null && !newPersonId.equals(oldPersonId);

                            if (nonActive) {
                                v.setCheckStatus("OUT OF SERVICE");
                                log.info("Machine {} set to non-active status '{}', forcing check_status=OUT OF SERVICE",
                                        existing.getMachineCode(), newStatus);
                            }

                            Machine snapshot = Machine.builder()
                                    .machineCode(existing.getMachineCode())
                                    .machineName(existing.getMachineName())
                                    .machineStatus(existing.getMachineStatus())
                                    .responsiblePersonName(existing.getResponsiblePersonName())
                                    .checkStatus(existing.getCheckStatus())
                                    .department(existing.getDepartment())
                                    .brand(existing.getBrand())
                                    .model(existing.getModel())
                                    .serialNumber(existing.getSerialNumber())
                                    .note(existing.getNote())
                                    .build();

                            Mono<Void> updateMachine = commonService.update(machineDTO.getId(), buildUpdateFromDTO(v), Machine.class).then();
                            Mono<Void> cancelRecords = nonActive ? cancelActiveRecords(existing.getMachineCode()) : Mono.empty();
                            Mono<Void> updateMaint   = nonActive ? Mono.empty() : updateMaintenanceRecords(existing.getMachineCode(), v);
                            Mono<Void> updateCal     = nonActive ? Mono.empty() : updateCalibrationRecord(existing.getMachineCode(), v);
                            Mono<Void> notify        = notifyMachineUpdate(snapshot, v, personChanged, newPersonId)
                                    .onErrorResume(e -> { log.warn("Notify update failed (non-blocking): {}", e.getMessage()); return Mono.empty(); });

                            // sync history ทุกครั้ง (ไม่ใช่เฉพาะตอนเปลี่ยนคน) → ครอบกรณีกลับมา active / เครื่องเก่าไม่มี history
                            boolean wasNonActive    = isNonActiveStatus(existing.getMachineStatus());
                            Long    effectivePerson = newPersonId != null ? newPersonId : oldPersonId;
                            Mono<Void> history = syncResponsibleHistory(existing.getMachineCode(), effectivePerson, !nonActive);

                            Mono<Void> dbWork = updateMachine.then(updateMaint).then(updateCal)
                                    .then(cancelRecords).then(history)
                                    .as(tx::transactional);

                            boolean needKpi = personChanged || nonActive != wasNonActive;
                            Mono<Void> kpi = !needKpi ? Mono.empty()
                                    : (oldPersonId != null ? kpiService.recalculateKpiForPerson(oldPersonId) : Mono.<Void>empty())
                                    .then(personChanged ? kpiService.recalculateKpiForPerson(newPersonId) : Mono.<Void>empty());

                            // ซิงก์ตาราง Lark ตามสถานะใหม่: UNDER MAINTENANCE → เพิ่ม/อัปเดต, อื่น ๆ → ลบทันที
                            Mono<Void> larkMaint = maintenanceLarkSync.syncMachine(existing.getId());

                            return dbWork.then(larkMaint).then(kpi).then(notify)
                                    .then(Mono.just(ApiResponse.<Void>success("MS003")));
                        }))
                .onErrorResume(ThrowException.class, e -> {
                    log.warn("Business validation failed during machine update: {}", e.getMessage());
                    return Mono.just(ApiResponse.<Void>error(e.getCode(), e.getMessage()));
                })
                .onErrorResume(e -> {
                    log.error("Failed to update the machine: {}", e.getMessage(), e);
                    return Mono.just(ApiResponse.<Void>error("MS004", e.getMessage()));
                });
    }

    private Mono<Void> updateMaintenanceRecords(String machineCode, MachineDTO dto) {
        if (dto.getMaintenanceList() == null || dto.getMaintenanceList().isEmpty()) {
            log.debug("No maintenanceList in DTO for machine={}, skipping maintenance update", machineCode);
            return Mono.empty();
        }
        Criteria deleteCriteria = Criteria.where("machine_code").is(machineCode)
                .and("actual_date").isNull()
                .and(Criteria.where("is_canceled").isNull().or("is_canceled").is(false));
        Machine machineRef = Machine.builder().machineCode(machineCode).machineName(dto.getMachineName()).build();
        return template.delete(Query.query(deleteCriteria), MaintenanceRecord.class)
                .doOnSuccess(count -> log.info("Deleted {} pending maintenance records for machine={}", count, machineCode))
                .then(createMaintenanceRecords(machineRef, dto.getMaintenanceList()))
                .onErrorResume(e -> {
                    log.error("Failed to update maintenance records for machine={}: {}", machineCode, e.getMessage(), e);
                    return Mono.empty();
                });
    }

    /**
     * อัปเดต calibration record จากหน้าแก้ไขเครื่อง
     * - due_date / years อัปเดตเสมอ
     * - field อื่นอัปเดตเฉพาะที่ส่งมา (null = คงค่าเดิม) กันฟอร์มเครื่องที่ไม่มีช่องสเปกไปล้างข้อมูลที่กรอกจากหน้า calibration
     */
    private Mono<Void> updateCalibrationRecord(String machineCode, MachineDTO dto) {
        if (dto.getCalibration() == null || dto.getCalibration().getDueDate() == null) {
            log.debug("No calibration in DTO for machine={}, skipping calibration update", machineCode);
            return Mono.empty();
        }
        CalibrationDTO cal = dto.getCalibration();

        if (cal.getId() != null) {
            DatabaseClient.GenericExecuteSpec spec = template.getDatabaseClient()
                    .sql("""
                        UPDATE calibration_record SET
                            due_date          = $1,
                            years             = $2,
                            start_date        = COALESCE($3,  start_date),
                            certificate_date  = COALESCE($4,  certificate_date),
                            mpe               = COALESCE($5,  mpe),
                            internal_mpe      = COALESCE($6,  internal_mpe),
                            max_repeatability = COALESCE($7,  max_repeatability),
                            resolution        = COALESCE($8,  resolution),
                            min_capacity      = COALESCE($9,  min_capacity),
                            max_capacity      = COALESCE($10, max_capacity),
                            mpe_refer         = COALESCE($11, mpe_refer),
                            refer_standard    = COALESCE($12, refer_standard),
                            calibration_by    = COALESCE($13, calibration_by),
                            result            = COALESCE($14, result),
                            correction_factor = COALESCE($15, correction_factor),
                            measurement_range = COALESCE($16, measurement_range),
                            remark            = COALESCE($17, remark),
                            attachment        = COALESCE($18, attachment)
                        WHERE id = $19 AND machine_code = $20
                    """)
                    .bind(0, cal.getDueDate())
                    .bind(1, String.valueOf(cal.getDueDate().getYear()));

            spec = bindNullable(spec, 2,  cal.getStartDate(),        LocalDate.class);
            spec = bindNullable(spec, 3,  cal.getCertificateDate(),  LocalDate.class);
            spec = bindNullable(spec, 4,  cal.getMpe(),              String.class);
            spec = bindNullable(spec, 5,  cal.getInternalMpe(),      String.class);
            spec = bindNullable(spec, 6,  cal.getMaxRepeatability(), String.class);
            spec = bindNullable(spec, 7,  cal.getResolution(),       String.class);
            spec = bindNullable(spec, 8,  cal.getMinCapacity(),      String.class);
            spec = bindNullable(spec, 9,  cal.getMaxCapacity(),      String.class);
            spec = bindNullable(spec, 10, cal.getMpeRefer(),         String.class);
            spec = bindNullable(spec, 11, cal.getReferStandard(),    String.class);
            spec = bindNullable(spec, 12, cal.getCalibrationBy(),    String.class);
            spec = bindNullable(spec, 13, cal.getResult(),           String.class);
            spec = bindNullable(spec, 14, cal.getCorrectionFactor(), String.class);
            spec = bindNullable(spec, 15, cal.getMeasurementRange(), String.class);
            spec = bindNullable(spec, 16, cal.getRemark(),           String.class);
            spec = bindNullable(spec, 17, cal.getAttachment(),       String.class);

            return spec
                    .bind(18, cal.getId())
                    .bind(19, machineCode)
                    .then()
                    .onErrorResume(e -> {
                        log.error("Failed to update calibration id={} for machine={}: {}", cal.getId(), machineCode, e.getMessage(), e);
                        return Mono.empty();
                    });
        }

        // ไม่มี id → อัปเดต record ล่าสุดที่ยังไม่ถูกยกเลิก ถ้าไม่มีให้สร้างใหม่
        Machine machineRef = Machine.builder().machineCode(machineCode).machineName(dto.getMachineName()).build();
        return template.selectOne(
                        Query.query(Criteria.where("machine_code").is(machineCode)
                                        .and(Criteria.where("is_canceled").isFalse().or("is_canceled").isNull()))
                                .sort(Sort.by(Sort.Direction.DESC, "id"))
                                .limit(1),
                        CalibrationRecord.class)
                .flatMap(existing -> {
                    existing.setDueDate(cal.getDueDate());
                    existing.setYears(String.valueOf(cal.getDueDate().getYear()));
                    applyIfPresent(existing, cal);
                    return template.update(existing).then();
                })
                .switchIfEmpty(Mono.defer(() -> createCalibrationRecord(machineRef, cal)))
                .onErrorResume(e -> {
                    log.error("Failed to upsert calibration for machine={}: {}", machineCode, e.getMessage(), e);
                    return Mono.empty();
                });
    }

    /** คัดลอกเฉพาะ field ที่ไม่เป็น null จาก DTO ลง entity (เกณฑ์เดียวกับ COALESCE ด้านบน) */
    private void applyIfPresent(CalibrationRecord target, CalibrationDTO src) {
        if (src.getStartDate()        != null) target.setStartDate(src.getStartDate());
        if (src.getCertificateDate()  != null) target.setCertificateDate(src.getCertificateDate());
        if (src.getMpe()              != null) target.setMpe(src.getMpe());
        if (src.getInternalMpe()      != null) target.setInternalMpe(src.getInternalMpe());
        if (src.getMaxRepeatability() != null) target.setMaxRepeatability(src.getMaxRepeatability());
        if (src.getResolution()       != null) target.setResolution(src.getResolution());
        if (src.getMinCapacity()      != null) target.setMinCapacity(src.getMinCapacity());
        if (src.getMaxCapacity()      != null) target.setMaxCapacity(src.getMaxCapacity());
        if (src.getMpeRefer()         != null) target.setMpeRefer(src.getMpeRefer());
        if (src.getReferStandard()    != null) target.setReferStandard(src.getReferStandard());
        if (src.getCalibrationBy()    != null) target.setCalibrationBy(src.getCalibrationBy());
        if (src.getResult()           != null) target.setResult(src.getResult());
        if (src.getCorrectionFactor() != null) target.setCorrectionFactor(src.getCorrectionFactor());
        if (src.getMeasurementRange() != null) target.setMeasurementRange(src.getMeasurementRange());
        if (src.getRemark()           != null) target.setRemark(src.getRemark());
        if (src.getAttachment()       != null) target.setAttachment(src.getAttachment());
    }

    private <T> DatabaseClient.GenericExecuteSpec bindNullable(
            DatabaseClient.GenericExecuteSpec spec, int index, T value, Class<T> type) {
        return value != null ? spec.bind(index, value) : spec.bindNull(index, type);
    }

    private Mono<Void> cancelActiveRecords(String machineCode) {
        LocalDate today = LocalDate.now();
        Mono<Void> cancelCal = template.getDatabaseClient()
                .sql("""
                    UPDATE calibration_record
                    SET is_canceled = TRUE, canceled_at = $1
                    WHERE machine_code = $2
                      AND certificate_date IS NULL
                      AND (is_canceled = FALSE OR is_canceled IS NULL)
                """)
                .bind(0, today).bind(1, machineCode).then();
        Mono<Void> cancelMaint = template.getDatabaseClient()
                .sql("""
                    UPDATE maintenance_record
                    SET is_canceled = TRUE, canceled_at = $1
                    WHERE machine_code = $2
                      AND actual_date IS NULL
                      AND (is_canceled = FALSE OR is_canceled IS NULL)
                """)
                .bind(0, today).bind(1, machineCode).then();
        return cancelCal.then(cancelMaint)
                .doOnSuccess(v -> log.info("Canceled active records for machine: {}", machineCode))
                .doOnError(e -> log.error("Failed to cancel records for machine {}: {}", machineCode, e.getMessage()));
    }

    // =========================================================================
    //  DELETE
    // =========================================================================

    public Mono<ApiResponse<Void>> delete(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return commonService.auditContext()
                .flatMap(ctx -> commonService.deleteEntitiesByIds(
                        ids, Machine.class, "MS005", "MS006", "MS007",
                        Machine::getMachineName,
                        names -> postDeleteTask(names, ctx.get("X-Member-Id"), ctx.get("X-Department-Id"))));

        // เก็บข้อมูลเครื่องไว้ก่อนลบ → หลังลบ เอาเครื่องที่หายไปจริงออกจากตาราง Lark
        return template.select(Query.query(Criteria.where("id").in(ids)), Machine.class).collectList()
                .flatMap(before -> commonService.auditContext()
                        .flatMap(ctx -> commonService.deleteEntitiesByIds(
                                ids, Machine.class, "MS005", "MS006", "MS007",
                                Machine::getMachineName,
                                names -> postDeleteTask(names, ctx.get("X-Member-Id"), ctx.get("X-Department-Id"))))
                        .flatMap(response -> template.select(Query.query(Criteria.where("id").in(ids)), Machine.class)
                                .map(Machine::getId).collect(java.util.stream.Collectors.toSet())
                                .flatMap(stillThere -> maintenanceLarkSync.removeMachines(
                                        before.stream().filter(m -> !stillThere.contains(m.getId())).toList()))
                                .onErrorResume(e -> { log.warn("Lark maintenance cleanup after delete failed: {}", e.getMessage()); return Mono.empty(); })
                                .thenReturn(response)));
    }

    // =========================================================================
    //  CHANGE RESPONSIBLE PERSON
    // =========================================================================

    public Mono<ApiResponse<Void>> changeResponsiblePerson(String machineCode, Long newPersonId) {
        return template.selectOne(Query.query(Criteria.where("machine_code").is(machineCode)), Machine.class)
                .switchIfEmpty(Mono.error(new ThrowException("MS030", "Machine not found: " + machineCode)))
                .flatMap(machine -> {
                    Long oldPersonId = machine.getResponsiblePersonId();
                    machine.setResponsiblePersonId(newPersonId);
                    Mono<Void> dbWork = template.update(machine).then()
                            .then(syncResponsibleHistory(machineCode, newPersonId,
                                    !isNonActiveStatus(machine.getMachineStatus())))
                            .as(tx::transactional);
                    Mono<Void> kpiOld = oldPersonId != null ? kpiService.recalculateKpiForPerson(oldPersonId) : Mono.empty();
                    return dbWork
                            .then(maintenanceLarkSync.syncMachine(machine.getId()))   // อัปเดตชื่อผู้รับผิดชอบใน Lark
                            .then(kpiOld)
                            .then(kpiService.recalculateKpiForPerson(newPersonId))
                            .then(Mono.just(ApiResponse.<Void>success("MS031")));
                })
                .onErrorResume(ThrowException.class, e -> Mono.just(ApiResponse.<Void>error(e.getCode(), e.getMessage())))
                .onErrorResume(e -> { log.error("Failed to change responsible person: {}", e.getMessage()); return Mono.just(ApiResponse.<Void>error("MS032", e.getMessage())); });
    }

    // =========================================================================
    //  REVIEW (สุ่มตรวจรายเดือน)
    //
    //  quota = ceil( เครื่องที่ยังไม่ถูกตรวจในปีนี้ ณ ต้นเดือน / เดือนที่เหลือรวมเดือนนี้ )
    //  - เครื่องเพิ่มกลางปี / เดือนที่ตรวจไม่ครบ → กระจายไปเดือนที่เหลืออัตโนมัติ
    //  - ธันวาคม ตัวหาร = 1 → ทุกเครื่องที่เหลือต้องตรวจ
    //  - สุ่มด้วย md5(machine_code || 'YYYY-MM') → ชุดเดิมตลอดเดือน ไม่สลับเมื่อรีเฟรช/เปลี่ยนหน้า
    //
    //  GET /review/summary   → ตัวเลขสรุป
    //  GET /review/pending   → รายการรอตรวจเดือนนี้ (แบ่งหน้า, รวมทั้งหมด = quota - ตรวจแล้วเดือนนี้)
    //  GET /review/reviewed  → รายการที่ตรวจแล้วทั้งปี (แบ่งหน้า)
    // =========================================================================

    private static final String REVIEW_SELECT = """
            SELECT m.id, m.machine_code, m.machine_name, m.last_review, m.review_by,
                   TRIM(CONCAT(mb.first_name, ' ', mb.last_name)) AS review_by_name
            FROM machine m
            LEFT JOIN member mb ON CAST(mb.id AS TEXT) = m.review_by
            """;

    private static final int REVIEW_MAX_PAGE_SIZE = 100;

    /** ตัวเลขที่ใช้คำนวณโควตาของเดือนปัจจุบัน */
    private record ReviewStats(
            LocalDate today, LocalDate yearStart, LocalDate monthStart, int remainingMonths,
            long totalActive, long pool, long reviewedYear, long reviewedMonth,
            int quota, int pendingSlots) {

        String seed() {
            return "%d-%02d".formatted(today.getYear(), today.getMonthValue());
        }
    }

    private Mono<ReviewStats> computeReviewStats() {
        LocalDate today      = LocalDate.now();
        LocalDate yearStart  = today.withDayOfYear(1);
        LocalDate monthStart = today.withDayOfMonth(1);
        int       remaining  = 13 - today.getMonthValue();   // รวมเดือนปัจจุบัน

        // pool = ยังไม่ถูกตรวจในปีนี้ "ก่อนเดือนนี้" (รวมที่ตรวจในเดือนนี้) → ค่าคงที่ตลอดเดือน
        String sql = """
                SELECT COUNT(*) AS total_active,
                       COUNT(*) FILTER (WHERE last_review IS NULL OR last_review < $1 OR last_review >= $2) AS pool,
                       COUNT(*) FILTER (WHERE last_review >= $1) AS reviewed_year,
                       COUNT(*) FILTER (WHERE last_review >= $2) AS reviewed_month
                FROM machine
                WHERE machine_status IN (%s)
                """.formatted(MachineStatus.sqlInClause());

        return template.getDatabaseClient().sql(sql)
                .bind(0, yearStart)
                .bind(1, monthStart)
                .map((row, meta) -> new long[]{
                        getLongValue(row, "total_active"),
                        getLongValue(row, "pool"),
                        getLongValue(row, "reviewed_year"),
                        getLongValue(row, "reviewed_month")})
                .one()
                .defaultIfEmpty(new long[4])
                .map(s -> {
                    int quota        = (int) Math.ceil((double) s[1] / remaining);
                    int pendingSlots = (int) Math.max(0, quota - s[3]);
                    return new ReviewStats(today, yearStart, monthStart, remaining,
                            s[0], s[1], s[2], s[3], quota, pendingSlots);
                });
    }

    public Mono<ApiResponse<ReviewSummaryDTO>> getReviewSummary() {
        return computeReviewStats()
                .map(st -> ApiResponse.<ReviewSummaryDTO>success("MS050", new ReviewSummaryDTO(
                        st.today().getYear(), st.today().getMonthValue(), st.remainingMonths(),
                        st.totalActive(), st.pool(), st.quota(),
                        st.reviewedYear(), st.reviewedMonth(), st.pendingSlots())))
                .onErrorResume(e -> {
                    log.error("Failed to build review summary: {}", e.getMessage(), e);
                    return Mono.just(ApiResponse.<ReviewSummaryDTO>error("MS051", e.getMessage()));
                });
    }

    /** รายการรอตรวจเดือนนี้ — ตัดชุดสุ่มที่ pendingSlots แล้วแบ่งหน้าภายในชุดนั้น */
    public Mono<ApiResponse<ReviewPageDTO>> getReviewPending(int index, int size) {
        int    safeIndex = Math.max(0, index);
        int    safeSize  = clampReviewPageSize(size);
        String activeIn  = MachineStatus.sqlInClause();

        return computeReviewStats()
                .flatMap(st -> {
                    int total  = st.pendingSlots();
                    int offset = safeIndex * safeSize;
                    if (offset >= total) return Mono.just(ReviewPageDTO.of(List.of(), safeIndex, safeSize, total));

                    int limit = Math.min(safeSize, total - offset);   // ไม่ให้เกินขอบเขตโควตา
                    return mapReviewItems(template.getDatabaseClient().sql(REVIEW_SELECT + """
                                    WHERE m.machine_status IN (%s)
                                      AND (m.last_review IS NULL OR m.last_review < $1)
                                    ORDER BY md5(m.machine_code || $2), m.id
                                    LIMIT $3 OFFSET $4
                                    """.formatted(activeIn))
                            .bind(0, st.yearStart())
                            .bind(1, st.seed())
                            .bind(2, limit)
                            .bind(3, offset))
                            .map(items -> ReviewPageDTO.of(items, safeIndex, safeSize, total));
                })
                .map(page -> ApiResponse.<ReviewPageDTO>success("MS050", page))
                .onErrorResume(e -> {
                    log.error("Failed to fetch pending review list: {}", e.getMessage(), e);
                    return Mono.just(ApiResponse.<ReviewPageDTO>error("MS051", e.getMessage()));
                });
    }

    /** รายการที่ตรวจแล้วตั้งแต่ต้นปีปัจจุบัน */
    public Mono<ApiResponse<ReviewPageDTO>> getReviewedInYear(int index, int size) {
        int            safeIndex = Math.max(0, index);
        int            safeSize  = clampReviewPageSize(size);
        LocalDate      yearStart = LocalDate.now().withDayOfYear(1);
        String         activeIn  = MachineStatus.sqlInClause();
        DatabaseClient db        = template.getDatabaseClient();

        Mono<Long> countMono = db.sql("""
                        SELECT COUNT(*) AS total
                        FROM machine
                        WHERE machine_status IN (%s)
                          AND last_review >= $1
                        """.formatted(activeIn))
                .bind(0, yearStart)
                .map((row, meta) -> getLongValue(row, "total"))
                .one()
                .defaultIfEmpty(0L);

        Mono<List<ReviewItemDTO>> itemsMono = mapReviewItems(db.sql(REVIEW_SELECT + """
                        WHERE m.machine_status IN (%s)
                          AND m.last_review >= $1
                        ORDER BY m.last_review DESC, m.id DESC
                        LIMIT $2 OFFSET $3
                        """.formatted(activeIn))
                .bind(0, yearStart)
                .bind(1, safeSize)
                .bind(2, safeIndex * safeSize));

        return Mono.zip(countMono, itemsMono)
                .map(t -> ApiResponse.<ReviewPageDTO>success("MS050",
                        ReviewPageDTO.of(t.getT2(), safeIndex, safeSize, t.getT1())))
                .onErrorResume(e -> {
                    log.error("Failed to fetch reviewed list: {}", e.getMessage(), e);
                    return Mono.just(ApiResponse.<ReviewPageDTO>error("MS051", e.getMessage()));
                });
    }

    private int clampReviewPageSize(int size) {
        return Math.min(REVIEW_MAX_PAGE_SIZE, Math.max(1, size));
    }

    private Mono<List<ReviewItemDTO>> mapReviewItems(DatabaseClient.GenericExecuteSpec spec) {
        return spec.map((row, meta) -> {
                    String name = row.get("review_by_name", String.class);
                    return new ReviewItemDTO(
                            getLongValue(row, "id"),
                            row.get("machine_code", String.class),
                            row.get("machine_name", String.class),
                            row.get("last_review",  LocalDate.class),
                            row.get("review_by",    String.class),
                            StringUtils.hasText(name) ? name : null);
                })
                .all()
                .collectList();
    }

    /** กดปุ่ม "ตรวจสอบแล้ว" → last_review = วันนี้, review_by = member id ของผู้ใช้ปัจจุบัน */
    public Mono<ApiResponse<Void>> markReviewed(Long id) {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(ctx -> (MemberPrincipal) Objects.requireNonNull(ctx.getAuthentication()).getPrincipal())
                .switchIfEmpty(Mono.error(new ThrowException("MS054", "Unauthenticated")))
                .flatMap(principal -> template.update(
                        Query.query(Criteria.where("id").is(id)),
                        Update.update("last_review", LocalDate.now())
                                .set("review_by", String.valueOf(principal.memberId()))
                                .set("updated_at", LocalDateTime.now()),
                        Machine.class))
                .map(count -> count > 0
                        ? ApiResponse.<Void>success("MS052")
                        : ApiResponse.<Void>error("MS053", "Machine not found with id: " + id))
                .onErrorResume(ThrowException.class, e -> Mono.just(ApiResponse.<Void>error(e.getCode(), e.getMessage())))
                .onErrorResume(e -> {
                    log.error("Failed to mark machine {} reviewed: {}", id, e.getMessage(), e);
                    return Mono.just(ApiResponse.<Void>error("MS053", e.getMessage()));
                });
    }

    // =========================================================================
    //  GET BY ROLE
    // =========================================================================

    public Mono<PagedResponse<MachineListDTO>> getByRole(
            String keyword, int index, int size, boolean mine,
            String checkStatus, String department, String machineStatus, String responsiblePersonName) {

        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(ctx -> (MemberPrincipal) Objects.requireNonNull(ctx.getAuthentication()).getPrincipal())
                .flatMap(principal -> {
                    String role     = principal.role();
                    Long   memberId = principal.memberId();
                    log.info(">>> getByRole role='{}' memberId={}", role, memberId);

                    if ("DEPARTMENT_ADMIN".equals(role)) {
                        return resolveDepartmentCodeByMemberId(memberId)
                                .flatMap(deptCode -> {
                                    log.info(">>> DEPARTMENT_ADMIN deptCode='{}' mine={}", deptCode, mine);
                                    Criteria base          = buildDepartmentAdminCriteria(deptCode, memberId, mine);
                                    Criteria finalCriteria = applyKeywordAndFilters(base, keyword, checkStatus, department, machineStatus, responsiblePersonName);
                                    Query    query         = Query.query(finalCriteria).with(commonService.pageable(index, size, "created_at"));
                                    return commonService.executePagedQuery(index, size, query, finalCriteria, Machine.class, this::convertMachineListDTOs);
                                });
                    }

                    Criteria base          = buildRoleBaseCriteria(role, memberId, mine);
                    Criteria finalCriteria = applyKeywordAndFilters(base, keyword, checkStatus, department, machineStatus, responsiblePersonName);
                    Query    query         = Query.query(finalCriteria).with(commonService.pageable(index, size, "created_at"));
                    return commonService.executePagedQuery(index, size, query, finalCriteria, Machine.class, this::convertMachineListDTOs);
                });
    }

    private Criteria buildDepartmentAdminCriteria(String departmentCode, Long memberId, boolean mine) {
        if (!StringUtils.hasText(departmentCode)) {
            log.warn("DEPARTMENT_ADMIN has no departmentCode, returning no-match criteria");
            return Criteria.where("department").is("__NO_MATCH__");
        }
        String prefix = toDeptPrefix(departmentCode);
        Criteria base = Criteria.where("department").like(prefix)
                .and(Criteria.where("machine_status").in(ACTIVE_STATUSES));
        if (mine) return base.and(Criteria.where("responsible_person_id").is(memberId));
        return base;
    }

    private Criteria buildRoleBaseCriteria(String role, Long memberId, boolean mine) {
        return switch (role) {
            case "ADMIN" -> Criteria.empty();
            case "MANAGER" -> {
                Criteria active = Criteria.where("machine_status").in(ACTIVE_STATUSES);
                yield mine
                        ? active.and(Criteria.where("responsible_person_id").is(memberId))
                        : active.and(Criteria.where("responsible_person_id").is(memberId).or("manager_id").is(memberId));
            }
            case "SUPERVISOR" -> {
                Criteria active = Criteria.where("machine_status").in(ACTIVE_STATUSES);
                yield mine
                        ? active.and(Criteria.where("responsible_person_id").is(memberId))
                        : active.and(Criteria.where("responsible_person_id").is(memberId).or("supervisor_id").is(memberId));
            }
            default -> Criteria.where("machine_status").in(ACTIVE_STATUSES)
                    .and(Criteria.where("responsible_person_id").is(memberId));
        };
    }

    private Criteria applyKeywordAndFilters(Criteria base, String keyword, String checkStatus,
                                            String department, String machineStatus, String responsiblePersonName) {
        Criteria criteria = base;
        if (StringUtils.hasText(keyword)) {
            String kw = "%" + keyword.trim() + "%";
            criteria = criteria.and(Criteria.where("machine_name").like(kw).ignoreCase(true)
                    .or("machine_code").like(kw).ignoreCase(true)
                    .or("responsible_person_name").like(kw).ignoreCase(true));
        }
        if (StringUtils.hasText(department))            criteria = criteria.and(Criteria.where("department").is(department));
        if (StringUtils.hasText(machineStatus))         criteria = criteria.and(Criteria.where("machine_status").is(machineStatus));
        if (StringUtils.hasText(checkStatus))           criteria = criteria.and(Criteria.where("check_status").is(checkStatus));
        if (StringUtils.hasText(responsiblePersonName)) criteria = criteria.and(Criteria.where("responsible_person_name").is(responsiblePersonName));
        return criteria;
    }

    // =========================================================================
    //  FILTER OPTIONS
    // =========================================================================

    public Mono<ApiResponse<FilterOptionsDTO>> getFilterOptions() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(ctx -> (MemberPrincipal) Objects.requireNonNull(ctx.getAuthentication()).getPrincipal())
                .flatMap(principal -> {
                    String role     = principal.role();
                    Long   memberId = principal.memberId();

                    if ("DEPARTMENT_ADMIN".equals(role)) {
                        return resolveDepartmentCodeByMemberId(memberId)
                                .flatMap(deptCode -> {
                                    String prefix = toDeptPrefix(deptCode);
                                    String filter = prefix != null ? "AND m.department LIKE '" + prefix + "'" : "AND 1=0";
                                    return buildFilterOptions(filter);
                                });
                    }

                    String roleFilter = switch (role) {
                        case "ADMIN"      -> "";
                        case "MANAGER"    -> "AND (m.responsible_person_id = " + memberId + " OR m.manager_id = " + memberId + ")";
                        case "SUPERVISOR" -> "AND (m.responsible_person_id = " + memberId + " OR m.supervisor_id = " + memberId + ")";
                        default           -> "AND m.responsible_person_id = " + memberId;
                    };
                    return buildFilterOptions(roleFilter);
                })
                .onErrorResume(e -> {
                    log.error("Failed to fetch filter options: {}", e.getMessage());
                    return Mono.just(ApiResponse.error("MS041", e.getMessage()));
                });
    }

    private Mono<ApiResponse<FilterOptionsDTO>> buildFilterOptions(String roleFilter) {
        String activeInClause = MachineStatus.sqlInClause();
        String sql = """
                SELECT DISTINCT
                    m.department,
                    d.department       AS department_name,
                    d.division         AS division,
                    m.machine_status,
                    m.check_status,
                    m.responsible_person_name
                FROM machine m
                LEFT JOIN department d ON m.department = d.department_code
                WHERE m.machine_status IN (%s)
                %s
                ORDER BY m.department, m.machine_status, m.check_status, m.responsible_person_name
                """.formatted(activeInClause, roleFilter);

        return template.getDatabaseClient().sql(sql)
                .map((row, meta) -> new Object[]{
                        row.get("department",              String.class),
                        row.get("department_name",         String.class),
                        row.get("division",                String.class),
                        row.get("machine_status",          String.class),
                        row.get("check_status",            String.class),
                        row.get("responsible_person_name", String.class)
                })
                .all().collectList()
                .map(rows -> {
                    Map<String, String> deptMap            = new LinkedHashMap<>();
                    Set<String>         machineStatuses    = new LinkedHashSet<>();
                    Set<String>         checkStatuses      = new LinkedHashSet<>();
                    Set<String>         responsiblePersons = new LinkedHashSet<>();
                    for (Object[] row : rows) {
                        String deptCode = (String) row[0];
                        String deptName = (String) row[1];
                        String division = (String) row[2];
                        if (deptCode != null && deptName != null) deptMap.putIfAbsent(deptCode, buildDeptLabel(deptName, division));
                        if (StringUtils.hasText((String) row[3])) machineStatuses.add((String) row[3]);
                        if (StringUtils.hasText((String) row[4])) checkStatuses.add((String) row[4]);
                        if (StringUtils.hasText((String) row[5])) responsiblePersons.add((String) row[5]);
                    }
                    List<Map<String, String>> departments = deptMap.entrySet().stream()
                            .map(e -> Map.of("code", e.getKey(), "name", e.getValue())).toList();
                    FilterOptionsDTO dto = new FilterOptionsDTO();
                    dto.setDepartments(departments);
                    dto.setMachineStatuses(new ArrayList<>(machineStatuses));
                    dto.setCheckStatuses(new ArrayList<>(checkStatuses));
                    dto.setResponsiblePersons(new ArrayList<>(responsiblePersons));
                    return ApiResponse.success("MS040", dto);
                });
    }

    public Flux<MachineSummaryDTO> getDepartmentSummaryWithRole() {
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(ctx -> (MemberPrincipal) Objects.requireNonNull(ctx.getAuthentication()).getPrincipal())
                .flatMapMany(principal -> {
                    String role     = principal.role();
                    Long   memberId = principal.memberId();

                    if ("DEPARTMENT_ADMIN".equals(role)) {
                        return resolveDepartmentCodeByMemberId(memberId)
                                .flatMapMany(deptCode -> {
                                    String prefix = toDeptPrefix(deptCode);
                                    String filter = prefix != null ? "AND m.department LIKE '" + prefix + "'" : "AND 1=0";
                                    return buildDepartmentSummary(filter);
                                });
                    }

                    String roleFilter = switch (role) {
                        case "ADMIN"      -> "";
                        case "MANAGER"    -> "AND (m.responsible_person_id = " + memberId + " OR m.manager_id = " + memberId + ")";
                        case "SUPERVISOR" -> "AND (m.responsible_person_id = " + memberId + " OR m.supervisor_id = " + memberId + ")";
                        default           -> "AND m.responsible_person_id = " + memberId;
                    };
                    return buildDepartmentSummary(roleFilter);
                });
    }

    private Flux<MachineSummaryDTO> buildDepartmentSummary(String roleFilter) {
        String activeInClause = MachineStatus.sqlInClause();
        String sql = """
            SELECT
                d.department_code,
                d.department as department_name,
                COUNT(m.id) as total,
                COUNT(CASE WHEN m.machine_status = 'OPERATIONAL'       THEN 1 END) as total_ready_to_use,
                COUNT(CASE WHEN m.machine_status = 'UNDER MAINTENANCE' THEN 1 END) as total_under_maintenance
            FROM machine m
            JOIN department d ON m.department = d.department_code
            WHERE m.machine_status IN (%s) %s
            GROUP BY d.department_code, d.department
            ORDER BY d.department
            """.formatted(activeInClause, roleFilter);

        return template.getDatabaseClient().sql(sql)
                .map((row, metadata) -> {
                    long total            = getLongValue(row, "total");
                    long readyToUse       = getLongValue(row, "total_ready_to_use");
                    long underMaintenance = getLongValue(row, "total_under_maintenance");
                    return MachineSummaryDTO.builder()
                            .department(row.get("department_code", String.class))
                            .departmentName(row.get("department_name", String.class))
                            .total(total)
                            .totalReadyToUse(readyToUse)
                            .totalUnderMaintenance(underMaintenance)
                            .readyRate(total > 0 ? (readyToUse * 100.0) / total : 0)
                            .build();
                })
                .all()
                .onErrorResume(e -> { log.error("Error fetching machine department summary with role", e); return Flux.empty(); });
    }

    public Mono<ListResponse<List<MachineListDTO>>> getList(String keyword, List<Long> ids, int index, int size) {
        Pageable pageable = PageRequest.of(index, size, Sort.by(Sort.Direction.DESC, "id"));
        boolean  hasIds   = ids != null && !ids.isEmpty();
        return commonService.getSelectedItems(hasIds, ids, index, size, Machine.class)
                .flatMap(selectedItems -> {
                    Criteria criteria = Criteria.empty();
                    if (StringUtils.hasText(keyword) && hasIds)
                        criteria = Criteria.where("machine_name").like("%" + keyword + "%").ignoreCase(true).and("id").notIn(ids);
                    else if (StringUtils.hasText(keyword))
                        criteria = Criteria.where("name").like("%" + keyword + "%").ignoreCase(true);
                    else if (hasIds)
                        criteria = Criteria.where("id").notIn(ids);
                    return commonService.getPagedList(index, size, criteria, selectedItems, pageable, Machine.class, this::convertMachineListDTOs);
                });
    }

    public Mono<ApiResponse<MachineResponseDTO>> getById(Long id) {
        return template.selectOne(Query.query(Criteria.where("id").is(id)), Machine.class)
                .switchIfEmpty(Mono.error(new ThrowException("MS018", "Machine not found with id: " + id)))
                .flatMap(machine -> {
                    String machineCode  = machine.getMachineCode();
                    String machineGroup = machine.getMachineGroupId();
                    String machineType  = machine.getMachineTypeId();
                    String deptCode     = machine.getDepartment();

                    if (machine.getQrCode() == null || machine.getQrCode().isEmpty())
                        return Mono.just(ApiResponse.<MachineResponseDTO>error("MS020", "QR code data is missing"));

                    Mono<List<CalibrationRecord>> calibMono = template.select(
                            Query.query(Criteria.where("machine_code").is(machineCode)).sort(Sort.by(Sort.Direction.DESC, "id")),
                            CalibrationRecord.class).collectList();
                    Mono<List<MaintenanceRecord>> maintMono = template.select(
                            Query.query(Criteria.where("machine_code").is(machineCode)).sort(Sort.by(Sort.Direction.ASC, "round")),
                            MaintenanceRecord.class).collectList();

                    // รายการที่ต้องตรวจเช็ก (machine_checklist / maintenance_checklist) ของเครื่องนี้
                    Mono<List<MachineChecklist>> machineChecklistMono = template.select(
                                    Query.query(Criteria.where("machine_code").is(machineCode)).sort(Sort.by(Sort.Direction.ASC, "id")),
                                    MachineChecklist.class)
                            .collectList()
                            .onErrorResume(e -> {
                                log.warn("Failed to load machine_checklist for {}: {}", machineCode, e.getMessage());
                                return Mono.just(List.of());
                            });
                    Mono<List<MaintenanceChecklist>> maintChecklistMono = template.select(
                                    Query.query(Criteria.where("machine_code").is(machineCode)).sort(Sort.by(Sort.Direction.ASC, "id")),
                                    MaintenanceChecklist.class)
                            .collectList()
                            .onErrorResume(e -> {
                                log.warn("Failed to load maintenance_checklist for {}: {}", machineCode, e.getMessage());
                                return Mono.just(List.of());
                            });

                    List<Long> auditIds = new ArrayList<>();
                    if (machine.getCreatedBy() != null) auditIds.add(machine.getCreatedBy());
                    if (machine.getUpdatedBy() != null) auditIds.add(machine.getUpdatedBy());
                    Mono<Map<Long, Member>> auditMono      = auditIds.isEmpty() ? Mono.just(new HashMap<>()) : commonService.fetchMembersByIds(auditIds);
                    Mono<String>            qrMono         = generateQRCodeReactive(machine.getQrCode(), machineCode);
                    Mono<String>            supNameMono    = resolveMemberName(machine.getSupervisorId());
                    Mono<String>            mgrNameMono    = resolveMemberName(machine.getManagerId());
                    Mono<String>            reviewNameMono = resolveMemberName(parseMemberId(machine.getReviewBy()));

                    Mono<String> groupNameMono = Mono.justOrEmpty(machineGroup)
                            .flatMap(gid -> template.getDatabaseClient()
                                    .sql("SELECT machine_group_name FROM machine_type WHERE machine_group_id = $1 LIMIT 1")
                                    .bind("$1", gid).map((row, meta) -> row.get("machine_group_name", String.class)).first())
                            .defaultIfEmpty(machineGroup != null ? machineGroup : "");

                    // [0] = machine_type_name, [1] = equipment_category, [2] = is_calibration ("true"/"false"/null)
                    // is_calibration ย้ายไปอยู่ที่ machine_type แล้ว (ไม่มีใน machine)
                    Mono<String[]> typeInfoMono = Mono.justOrEmpty(machineType)
                            .filter(tid -> machineGroup != null)
                            .flatMap(tid -> template.getDatabaseClient()
                                    .sql("SELECT machine_type_name, equipment_category, is_calibration FROM machine_type " +
                                            "WHERE machine_group_id = $1 AND machine_type_id = $2 LIMIT 1")
                                    .bind("$1", machineGroup).bind("$2", tid)
                                    .map((row, meta) -> {
                                        Boolean isCal = row.get("is_calibration", Boolean.class);
                                        return new String[]{
                                                row.get("machine_type_name",  String.class),
                                                row.get("equipment_category", String.class),
                                                isCal != null ? isCal.toString() : null};
                                    })
                                    .first())
                            .defaultIfEmpty(new String[]{ machineType != null ? machineType : "", null, null });

                    Mono<String> deptNameMono = Mono.justOrEmpty(deptCode)
                            .flatMap(code -> template.selectOne(Query.query(Criteria.where("department_code").is(code)), Department.class)
                                    .map(dept -> buildDeptLabel(dept.getDepartment(), dept.getDivision())))
                            .defaultIfEmpty(deptCode != null ? deptCode : "");

                    return Mono.zip(calibMono, maintMono, auditMono, qrMono, supNameMono, mgrNameMono)
                            .flatMap(t6 -> Mono.zip(groupNameMono, typeInfoMono, deptNameMono, reviewNameMono,
                                            machineChecklistMono, maintChecklistMono)
                                    .map(t4 -> {
                                        MachineResponseDTO dto = MachineResponseDTO.from(machine,
                                                machine.getCreatedBy() != null ? AuditMemberDTO.from(t6.getT3().get(machine.getCreatedBy())) : null,
                                                machine.getUpdatedBy() != null ? AuditMemberDTO.from(t6.getT3().get(machine.getUpdatedBy())) : null);
                                        dto.setCalibrationRecords(t6.getT1().stream().map(CalibrationResponseDTO::from).toList());
                                        dto.setMaintenanceRecords(t6.getT2().stream().map(MaintenanceResponseDTO::from).toList());
                                        dto.setQrCode(t6.getT4());
                                        dto.setSupervisorName(t6.getT5());
                                        dto.setManagerName(t6.getT6());
                                        dto.setMachineGroupName(t4.getT1());
                                        dto.setMachineTypeName(t4.getT2()[0]);
                                        dto.setEquipmentCategory(t4.getT2()[1]);
                                        dto.setIsCalibration(Boolean.parseBoolean(t4.getT2()[2]));
                                        dto.setDepartmentName(t4.getT3());
                                        dto.setReviewByName(StringUtils.hasText(t4.getT4()) ? t4.getT4() : null);
                                        dto.setMachineChecklists(t4.getT5());
                                        dto.setMaintenanceChecklists(t4.getT6());
                                        return ApiResponse.success("MS017", dto);
                                    }));
                })
                .onErrorResume(ThrowException.class, e -> Mono.just(ApiResponse.error(e.getCode(), e.getMessage())))
                .onErrorResume(e -> { log.error("Failed to fetch machine {}: {}", id, e.getMessage(), e); return Mono.just(ApiResponse.error("MS019", e.getMessage() != null ? e.getMessage() : "Unknown error")); });
    }

    public Mono<ApiResponse<Machine>> getByMachineCode(String machineCode) {
        return template.selectOne(
                        Query.query(Criteria.where("machine_code").is(machineCode)
                                .and("machine_status").is(MachineStatus.OPERATIONAL.getDbValue())),
                        Machine.class)
                .map(m -> ApiResponse.success("MS017", m))
                .switchIfEmpty(Mono.just(ApiResponse.error("MS018", "Machine not found or not operational: " + machineCode)))
                .onErrorResume(e -> Mono.just(ApiResponse.error("MS019", e.getMessage() != null ? e.getMessage() : "Unknown error")));
    }

    public Flux<Machine> getAll() {
        return template.select(Query.empty().sort(Sort.by(Sort.Direction.ASC, "id")), Machine.class);
    }

    public Mono<Machine> getMachineById(Long id) {
        return template.selectOne(Query.query(Criteria.where("id").is(id)), Machine.class);
    }

    // =========================================================================
    //  VALIDATE / BUILD
    // =========================================================================

    public Mono<MachineDTO> validateData(MachineDTO dto, boolean isUpdate) {
        if (dto.getDepartment()          == null || dto.getDepartment().isEmpty())     return Mono.error(new ThrowException("MS008", "Department is required"));
        if (dto.getMachineCode()         == null || dto.getMachineCode().isEmpty())    return Mono.error(new ThrowException("MS009", "Machine code is required"));
        if (dto.getMachineName()         == null || dto.getMachineName().isEmpty())    return Mono.error(new ThrowException("MS010", "Machine name is required"));
        if (dto.getMachineStatus()       == null || dto.getMachineStatus().isEmpty())  return Mono.error(new ThrowException("MS011", "Machine status is required"));
        if (dto.getMachineTypeId()       == null || dto.getMachineTypeId().isEmpty())  return Mono.error(new ThrowException("MS012", "Machine type is required"));
        if (dto.getResetPeriod()         == null || dto.getResetPeriod().isEmpty())    return Mono.error(new ThrowException("MS013", "Reset period is required"));
        if (dto.getResponsiblePersonId() == null)                                      return Mono.error(new ThrowException("MS014", "Responsible person is required"));
        if (dto.getMachineGroupId()      == null || dto.getMachineGroupId().isEmpty()) return Mono.error(new ThrowException("MS016", "Machine group is required"));
        // บังคับเฉพาะตอนสร้าง — หน้า edit ที่ยังไม่ส่ง isNew จะไม่พัง
        if (!isUpdate && dto.getIsNew()  == null)                                      return Mono.error(new ThrowException("MS021", "Is new machine is required"));
        if (dto.getRegisterId() != null) dto.setNote("REF:REGISTER-" + dto.getRegisterId());

        // ── ตอนสร้าง: ประเภทเครื่องที่ตั้ง is_maintenance / is_calibration ต้องมีข้อมูลนั้นมาด้วย ──
        Mono<MachineDTO> typeCheck = isUpdate ? Mono.just(dto) : template.selectOne(
                        Query.query(Criteria.where("machine_group_id").is(dto.getMachineGroupId())
                                .and("machine_type_id").is(dto.getMachineTypeId())),
                        MachineType.class)
                .flatMap(type -> {
                    boolean noMaint = dto.getMaintenanceList() == null || dto.getMaintenanceList().isEmpty();
                    boolean noCal   = dto.getCalibration() == null || dto.getCalibration().getDueDate() == null;
                    if (Boolean.TRUE.equals(type.getIsMaintenance()) && noMaint)
                        return Mono.<MachineDTO>error(new ThrowException("MS023", "Maintenance schedule is required for this machine type"));
                    if (Boolean.TRUE.equals(type.getIsCalibration()) && noCal)
                        return Mono.<MachineDTO>error(new ThrowException("MS024", "Calibration due date is required for this machine type"));
                    return Mono.just(dto);
                })
                .defaultIfEmpty(dto);

        String prefix = dto.getMachineCode().substring(0, Math.min(8, dto.getMachineCode().length()));
        return typeCheck.then(template.select(Query.query(Criteria.where("machine_code").like(prefix + "%")), Machine.class)
                .collectList()
                .flatMap(existing -> {
                    if (!isUpdate) {
                        int max = existing.stream()
                                .map(Machine::getMachineCode).filter(c -> c.length() > 9)
                                .mapToInt(c -> { try { return Integer.parseInt(c.substring(9)); } catch (NumberFormatException e) { return 0; } })
                                .max().orElse(0);
                        String newCode = prefix + "-" + String.format("%04d", max + 1);
                        dto.setMachineCode(newCode);
                        dto.setCheckStatus("PENDING");
                        dto.setQrCode(String.format("{\"status\": true, \"code\": \"%s\"}", newCode));
                    }
                    return Mono.just(dto);
                }));
    }

    public Machine buildFromDTO(MachineDTO dto) {
        return Machine.builder()
                .checkStatus(dto.getCheckStatus()).cancelDate(dto.getCancelDate()).department(dto.getDepartment())
                .machineGroupId(dto.getMachineGroupId()).image(dto.getImage()).machineCode(dto.getMachineCode())
                .model(dto.getModel()).brand(dto.getBrand()).machineName(dto.getMachineName())
                .machineNumber(dto.getMachineNumber()).machineStatus(dto.getMachineStatus())
                .machineTypeId(dto.getMachineTypeId()).maintenancePeriod(dto.getMaintenancePeriod())
                .managerId(dto.getManagerId()).qrCode(dto.getQrCode()).resetPeriod(dto.getResetPeriod())
                .responsiblePersonId(dto.getResponsiblePersonId()).responsiblePersonName(dto.getResponsiblePersonName())
                .serialNumber(dto.getSerialNumber()).supervisorId(dto.getSupervisorId())
                .workInstruction(dto.getWorkInstruction()).note(dto.getNote()).businessUnit(dto.getBusinessUnit())
                .registerId(dto.getRegisterId()).registerDate(dto.getRegisterDate())
                .certificatePeriod(dto.getCertificatePeriod()).reasonCancel(dto.getReasonCancel())
                .hasWarranty(dto.getHasWarranty())
                .warrantyNote("YES".equals(dto.getHasWarranty()) ? dto.getWarrantyNote() : null)
                .warrantyExpireDate("YES".equals(dto.getHasWarranty()) && dto.getWarrantyExpireDate() != null
                        ? dto.getWarrantyExpireDate().toLocalDate() : null)
                .warrantyFiles("YES".equals(dto.getHasWarranty()) ? dto.getWarrantyFiles() : null)
                .isNew(dto.getIsNew())
                .build();
    }

    /** หมายเหตุ: ไม่แตะ last_review / review_by — แก้ได้ผ่าน markReviewed() เท่านั้น */
    private Update buildUpdateFromDTO(MachineDTO dto) {
        Map<SqlIdentifier, Object> p = new HashMap<>();
        addIfNotNull(p, "machine_code",            dto.getMachineCode());
        addIfNotNull(p, "machine_name",            dto.getMachineName());
        addIfNotNull(p, "machine_number",          dto.getMachineNumber());
        addIfNotNull(p, "model",                   dto.getModel());
        addIfNotNull(p, "brand",                   dto.getBrand());
        addIfNotNull(p, "machine_type_id",         dto.getMachineTypeId());
        addIfNotNull(p, "serial_number",           dto.getSerialNumber());
        addIfNotNull(p, "department",              dto.getDepartment());
        addIfNotNull(p, "business_unit",           dto.getBusinessUnit());
        addIfNotNull(p, "machine_status",          dto.getMachineStatus());
        p.put(SqlIdentifier.quoted("cancel_date"),   dto.getCancelDate());
        p.put(SqlIdentifier.quoted("reason_cancel"), dto.getReasonCancel());
        addIfNotNull(p, "machine_group_id",        dto.getMachineGroupId());
        addIfNotNull(p, "maintenance_period",      dto.getMaintenancePeriod());
        addIfNotNull(p, "certificate_period",      dto.getCertificatePeriod());
        addIfNotNull(p, "reset_period",            dto.getResetPeriod());
        addIfNotNull(p, "responsible_person_name", dto.getResponsiblePersonName());
        addIfNotNull(p, "work_instruction",        dto.getWorkInstruction());
        addIfNotNull(p, "register_id",             dto.getRegisterId());
        addIfNotNull(p, "register_date",           dto.getRegisterDate());
        addIfNotNull(p, "note",                    dto.getNote());
        addIfNotNull(p, "has_warranty",            dto.getHasWarranty());
        addIfNotNull(p, "is_new",                  dto.getIsNew());
        if (dto.getCheckStatus() != null) p.put(SqlIdentifier.quoted("check_status"), dto.getCheckStatus());
        p.put(SqlIdentifier.quoted("updated_at"),           LocalDateTime.now());
        p.put(SqlIdentifier.quoted("warranty_note"),        "YES".equals(dto.getHasWarranty()) ? dto.getWarrantyNote() : null);
        p.put(SqlIdentifier.quoted("warranty_expire_date"), "YES".equals(dto.getHasWarranty()) && dto.getWarrantyExpireDate() != null ? dto.getWarrantyExpireDate().toLocalDate() : null);
        p.put(SqlIdentifier.quoted("warranty_files"),       "YES".equals(dto.getHasWarranty()) ? dto.getWarrantyFiles() : null);
        p.put(SqlIdentifier.quoted("responsible_person_id"), dto.getResponsiblePersonId());
        p.put(SqlIdentifier.quoted("supervisor_id"),         dto.getSupervisorId());
        p.put(SqlIdentifier.quoted("manager_id"),            dto.getManagerId());
        String imageVal = dto.getImage();
        p.put(SqlIdentifier.quoted("image"), imageVal != null && imageVal.isBlank() ? null : imageVal);
        String wiVal = dto.getWorkInstruction();
        p.put(SqlIdentifier.quoted("work_instruction"), wiVal != null && wiVal.isBlank() ? null : wiVal);
        return Update.from(p);
    }

    // =========================================================================
    //  PRIVATE HELPERS
    // =========================================================================

    private String buildDeptLabel(String deptName, String division) {
        if (deptName == null) return "";
        if (StringUtils.hasText(division)) return deptName + " - " + division.trim();
        return deptName;
    }

    private Mono<String> resolveMemberName(Long memberId) {
        if (memberId == null) return Mono.just("");
        return template.selectOne(Query.query(Criteria.where("id").is(memberId)), Member.class)
                .map(m -> m.getFirstName() + " " + m.getLastName()).defaultIfEmpty("");
    }

    /** review_by เก็บเป็น String → แปลงเป็น member id (ค่าที่ไม่ใช่ตัวเลขคืน null) */
    private Long parseMemberId(String value) {
        if (!StringUtils.hasText(value)) return null;
        try { return Long.valueOf(value.trim()); }
        catch (NumberFormatException e) { return null; }
    }

    private Mono<MachineDTO> resolveDepartmentFields(MachineDTO dto) {
        if (dto.getDepartment() == null || dto.getDepartment().isBlank()) return Mono.just(dto);
        return template.selectOne(Query.query(Criteria.where("department_code").is(dto.getDepartment())), Department.class)
                .map(dept -> { dto.setBusinessUnit(dept.getBusinessUnit()); return dto; })
                .defaultIfEmpty(dto);
    }

    private Flux<MachineListDTO> convertMachineListDTOs(List<Machine> machines) {
        List<String> codes = machines.stream().map(Machine::getDepartment).filter(Objects::nonNull).distinct().toList();
        if (codes.isEmpty()) return Flux.fromIterable(machines).map(machine -> MachineListDTO.from(machine, ""));
        return template.select(Query.query(Criteria.where("department_code").in(codes)), Department.class)
                .collectMap(Department::getDepartmentCode, dept -> buildDeptLabel(dept.getDepartment(), dept.getDivision()))
                .flatMapMany(deptMap -> Flux.fromIterable(machines)
                        .map(machine -> {
                            String label = deptMap.getOrDefault(machine.getDepartment(), machine.getDepartment() != null ? machine.getDepartment() : "");
                            return MachineListDTO.from(machine, label);
                        }));
    }

    private Mono<String> generateQRCodeReactive(String qrContent, String machineCode) {
        return Mono.fromCallable(() -> generateQRCodeSync(qrContent, machineCode))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorMap(e -> new RuntimeException("Error generating QR code: " + e.getMessage(), e));
    }

    private String generateQRCodeSync(String qrContent, String machineCode) {
        try {
            int qrSize = 200, textAreaHeight = 30, totalHeight = qrSize + textAreaHeight;
            BitMatrix bitMatrix = new QRCodeWriter().encode(qrContent, BarcodeFormat.QR_CODE, qrSize, qrSize);
            BufferedImage img = new BufferedImage(qrSize, totalHeight, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,      RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE); g.fillRect(0, 0, qrSize, totalHeight);
            g.setColor(Color.BLACK);
            for (int x = 0; x < qrSize; x++)
                for (int y = 0; y < qrSize; y++)
                    if (bitMatrix.get(x, y)) g.fillRect(x, y, 1, 1);
            Font font = new Font(Font.SANS_SERIF, Font.BOLD, 12);
            g.setFont(font);
            FontMetrics fm = g.getFontMetrics();
            g.drawString(machineCode, (qrSize - fm.stringWidth(machineCode)) / 2, qrSize + (textAreaHeight / 2) + (fm.getAscent() / 2));
            g.dispose();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(img, "PNG", baos);
            return "data:image/png;base64," + Base64.getEncoder().encodeToString(baos.toByteArray());
        } catch (WriterException | IOException e) {
            throw new RuntimeException("Failed to generate QR code", e);
        }
    }

    private void addIfNotNull(Map<SqlIdentifier, Object> params, String fieldName, Object value) {
        if (value != null) params.put(SqlIdentifier.quoted(fieldName), value);
    }

    private Mono<Void> notifyAdminsNewMachine(Machine machine) {
        return template.select(Query.query(Criteria.where("role_type").is("ADMIN").and("status").is("ACTIVE")), Member.class)
                .collectList()
                .flatMap(admins -> {
                    if (admins.isEmpty()) { log.info("No active ADMIN found, skip Lark notification"); return Mono.empty(); }
                    List<String> mobiles = admins.stream().map(Member::getMobiles).filter(m -> m != null && !m.isBlank()).distinct().toList();
                    Mono<List<String>> mobilesMono = machine.getResponsiblePersonId() == null
                            ? Mono.just(mobiles)
                            : template.selectOne(Query.query(Criteria.where("id").is(machine.getResponsiblePersonId())), Member.class)
                            .map(resp -> {
                                List<String> all = new ArrayList<>(mobiles);
                                if (resp.getMobiles() != null && !resp.getMobiles().isBlank() && !all.contains(resp.getMobiles())) all.add(resp.getMobiles());
                                return all;
                            }).defaultIfEmpty(mobiles);
                    return mobilesMono.flatMap(allMobiles -> {
                        if (allMobiles.isEmpty()) { log.warn("No mobile numbers found for notification, skip"); return Mono.empty(); }
                        return larkService.batchGetOpenIdsByMobile(allMobiles)
                                .flatMap(openIdMap -> Flux.fromIterable(openIdMap.values())
                                        .flatMap(openId -> larkService.sendMachineNotification(openId, machine)
                                                .onErrorResume(e -> { log.warn("Failed to notify openId={}: {}", openId, e.getMessage()); return Mono.empty(); }))
                                        .then());
                    });
                });
    }

    private Mono<Void> notifyMachineUpdate(Machine before, MachineDTO after, boolean personChanged, Long newPersonId) {
        List<String> changes = new ArrayList<>();
        if (!Objects.equals(before.getMachineStatus(),         after.getMachineStatus()))         changes.add("**สถานะเครื่องจักร**\\n"   + nullSafe(before.getMachineStatus())        + " → " + nullSafe(after.getMachineStatus()));
        if (!Objects.equals(before.getResponsiblePersonName(), after.getResponsiblePersonName())) changes.add("**ผู้รับผิดชอบ**\\n"      + nullSafe(before.getResponsiblePersonName()) + " → " + nullSafe(after.getResponsiblePersonName()));
        if (!Objects.equals(before.getDepartment(),            after.getDepartment()))            changes.add("**แผนก**\\n"               + nullSafe(before.getDepartment())           + " → " + nullSafe(after.getDepartment()));
        if (!Objects.equals(before.getBrand(),                 after.getBrand()))                 changes.add("**แบรนด์**\\n"             + nullSafe(before.getBrand())                + " → " + nullSafe(after.getBrand()));
        if (!Objects.equals(before.getModel(),                 after.getModel()))                 changes.add("**รุ่น**\\n"               + nullSafe(before.getModel())                + " → " + nullSafe(after.getModel()));
        if (!Objects.equals(before.getSerialNumber(),          after.getSerialNumber()))          changes.add("**หมายเลขซีเรียล**\\n"    + nullSafe(before.getSerialNumber())         + " → " + nullSafe(after.getSerialNumber()));
        if (!Objects.equals(before.getNote(),                  after.getNote()))                  changes.add("**หมายเหตุ**\\nมีการเปลี่ยนแปลง");

        if (changes.isEmpty()) { log.info("No changes detected for machine {}, skip notification", before.getMachineCode()); return Mono.empty(); }

        Mono<List<String>> adminMobilesMono = template.select(
                        Query.query(Criteria.where("role_type").is("ADMIN").and("status").is("ACTIVE")), Member.class)
                .map(Member::getMobiles).filter(m -> m != null && !m.isBlank()).distinct().collectList();

        Mono<String> newResponsibleMobileMono = (personChanged && newPersonId != null)
                ? template.selectOne(Query.query(Criteria.where("id").is(newPersonId)), Member.class)
                .map(m -> m.getMobiles() != null ? m.getMobiles() : "").defaultIfEmpty("")
                : Mono.just("");
        return Mono.zip(adminMobilesMono, newResponsibleMobileMono)
                .flatMap(tuple -> {
                    List<String> mobiles = new ArrayList<>(tuple.getT1());
                    String newRespMobile = tuple.getT2();
                    if (!newRespMobile.isBlank() && !mobiles.contains(newRespMobile)) mobiles.add(newRespMobile);
                    if (mobiles.isEmpty()) { log.info("No mobile numbers found for machine update notification, skip"); return Mono.<Void>empty(); }
                    String cardJson = buildMachineUpdateDiffCardJson(before, changes);
                    return larkService.batchGetOpenIdsByMobile(mobiles)
                            .flatMap(openIdMap -> Flux.fromIterable(openIdMap.values())
                                    .flatMap(openId -> larkService.sendCardMessage(openId, cardJson)
                                            .onErrorResume(e -> { log.warn("Failed to notify update openId={}: {}", openId, e.getMessage()); return Mono.empty(); }))
                                    .then());
                })
                .onErrorResume(e -> { log.warn("Machine update notification failed (non-blocking): {}", e.getMessage()); return Mono.empty(); });
    }

    private String buildMachineUpdateDiffCardJson(Machine before, List<String> changes) {
        StringBuilder elements = new StringBuilder();
        elements.append(String.format(
                "{\"tag\":\"div\",\"fields\":["
                        + "{\"is_short\":true,\"text\":{\"tag\":\"lark_md\",\"content\":\"**รหัสเครื่องจักร**\\n%s\"}},"
                        + "{\"is_short\":true,\"text\":{\"tag\":\"lark_md\",\"content\":\"**ชื่อเครื่องจักร**\\n%s\"}}"
                        + "]},"
                        + "{\"tag\":\"hr\"},"
                        + "{\"tag\":\"div\",\"text\":{\"tag\":\"lark_md\",\"content\":\"**รายการที่เปลี่ยนแปลง**\"}},",
                nullSafe(before.getMachineCode()), nullSafe(before.getMachineName())));
        for (int i = 0; i < changes.size(); i++) {
            elements.append(String.format(
                    "{\"tag\":\"div\",\"text\":{\"tag\":\"lark_md\",\"content\":\"%s\"}}", changes.get(i)));
            if (i < changes.size() - 1) elements.append(",");
        }
        return String.format("{"
                + "\"config\":{\"wide_screen_mode\":true},"
                + "\"header\":{\"title\":{\"tag\":\"plain_text\",\"content\":\"อัปเดตข้อมูลเครื่องจักร \"},\"template\":\"orange\"},"
                + "\"elements\":[%s]}", elements);
    }

    private Mono<Void> postDeleteTask(List<String> names, Long memberId, Long departmentId) {
        return Mono.empty();
    }

    private Long getLongValue(io.r2dbc.spi.Row row, String columnName) {
        Object v = row.get(columnName);
        return switch (v) {
            case Long l        -> l;
            case Number n      -> n.longValue();
            case null, default -> 0L;
        };
    }
}