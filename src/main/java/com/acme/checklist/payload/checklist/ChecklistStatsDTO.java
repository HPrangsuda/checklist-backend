package com.acme.checklist.payload.checklist;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * สถิติ checklist รายเดือน ต่อแผนก — ความหมายของแต่ละ field ดู ChecklistService → STATS MAPPING
 * department = "__ALL__" คือแถวรวมทุกแผนก, "UNASSIGNED" คือไม่ระบุแผนก
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChecklistStatsDTO {
    private String department;
    private Integer month;
    private Integer year;

    /** ต้องตรวจ (เป้า KPI) — 0 = เดือนนั้นไม่มี KPI */
    private Long checkAll;
    /** ตรวจนอกรอบ (ตรวจจริงแต่ไม่นับ KPI และไม่ใช่บันทึกอัตโนมัติ) */
    private Long offCycle;

    private Long dailyUse;
    private Long weeklyCheckDone;
    private Long weeklyCheckWaitLeader;
    private Long weeklyCheckWaitManager;
    private Integer weeklyCheckPercent;
    private Integer weeklyApprovePercent;
    private Long notCheckDone;
    private Long notCheckDoneNotCheck;
    private Long notCheckWaitLeader;
    private Long notCheckWaitManager;
    private Integer notCheckApprovePercent;
    private Integer notCheckApprovePercentFinal;
}