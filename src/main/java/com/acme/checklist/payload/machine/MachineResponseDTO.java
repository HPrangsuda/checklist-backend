package com.acme.checklist.payload.machine;

import com.acme.checklist.entity.Machine;
import com.acme.checklist.entity.MachineChecklist;
import com.acme.checklist.entity.MaintenanceChecklist;
import com.acme.checklist.payload.audit.AuditMemberDTO;
import com.acme.checklist.payload.calibration.CalibrationResponseDTO;
import com.acme.checklist.payload.maintenance.MaintenanceResponseDTO;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MachineResponseDTO {
    private Long id;
    private String machineCode;
    private String machineName;
    private String machineGroupId;
    private String machineGroupName;
    private String machineTypeId;
    private String machineTypeName;
    /** มาจาก machine_type.equipment_category (set ใน MachineService.getById) */
    private String equipmentCategory;
    private String machineStatus;
    private String checkStatus;
    private String model;
    private String brand;
    private String serialNumber;
    private String businessUnit;
    private String department;
    private String departmentName;
    private String registerId;
    private LocalDate registerDate;
    private LocalDate cancelDate;
    private String reasonCancel;
    /** มาจาก machine_type.is_calibration (set ใน MachineService.getById) */
    private Boolean isCalibration;
    private String certificatePeriod;
    private String maintenancePeriod;
    private String image;
    private String machineNumber;
    private String qrCode;
    private String resetPeriod;
    private String note;
    private Long responsiblePersonId;
    private String responsiblePersonName;
    private Long supervisorId;
    private String supervisorName;
    private Long managerId;
    private String managerName;
    private String workInstruction;

    // ── review ────────────────────────────────────────────────────────────────
    private LocalDate lastReview;
    private String    reviewBy;
    private String    reviewByName;

    // ── warranty ──────────────────────────────────────────────────────────────
    private String    hasWarranty;
    private String    warrantyNote;
    private LocalDate warrantyExpireDate;
    private String    warrantyFiles;

    private Boolean isNew;

    private AuditMemberDTO createdBy;
    private AuditMemberDTO updatedBy;

    private List<CalibrationResponseDTO> calibrationRecords;
    private List<MaintenanceResponseDTO> maintenanceRecords;

    // ── รายการที่ต้องตรวจเช็ก (set ใน MachineService.getById) ──────────────────
    private List<MachineChecklist>     machineChecklists;
    private List<MaintenanceChecklist> maintenanceChecklists;

    public static MachineResponseDTO from(Machine machine, AuditMemberDTO createdBy, AuditMemberDTO updatedBy) {
        if (machine == null) return null;
        return MachineResponseDTO.builder()
                .id(machine.getId())
                .checkStatus(machine.getCheckStatus())
                .cancelDate(machine.getCancelDate())
                .department(machine.getDepartment())
                .machineGroupId(machine.getMachineGroupId())
                .image(machine.getImage())
                .machineCode(machine.getMachineCode())
                .model(machine.getModel())
                .brand(machine.getBrand())
                .machineName(machine.getMachineName())
                .machineNumber(machine.getMachineNumber())
                .machineStatus(machine.getMachineStatus())
                .machineTypeId(machine.getMachineTypeId())
                .maintenancePeriod(machine.getMaintenancePeriod())
                .managerId(machine.getManagerId())
                .qrCode(machine.getQrCode())
                .resetPeriod(machine.getResetPeriod())
                .responsiblePersonId(machine.getResponsiblePersonId())
                .responsiblePersonName(machine.getResponsiblePersonName())
                .serialNumber(machine.getSerialNumber())
                .supervisorId(machine.getSupervisorId())
                .workInstruction(machine.getWorkInstruction())
                .note(machine.getNote())
                .businessUnit(machine.getBusinessUnit())
                .registerId(machine.getRegisterId() != null ? machine.getRegisterId() : null)
                .registerDate(machine.getRegisterDate())
                .certificatePeriod(machine.getCertificatePeriod())
                .reasonCancel(machine.getReasonCancel())
                // ── review ────────────────────────────────────────────────────
                .lastReview(machine.getLastReview())
                .reviewBy(machine.getReviewBy())
                // ── warranty ──────────────────────────────────────────────────
                .hasWarranty(machine.getHasWarranty())
                .warrantyNote(machine.getWarrantyNote())
                .warrantyExpireDate(machine.getWarrantyExpireDate())
                .warrantyFiles(machine.getWarrantyFiles())
                .isNew(machine.getIsNew())
                .createdBy(createdBy)
                .updatedBy(updatedBy)
                .build();
    }
}