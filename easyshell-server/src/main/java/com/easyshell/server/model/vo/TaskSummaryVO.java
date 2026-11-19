package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Task;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/** Task list projection: no full script body or job output. */
@Data
@Builder
public class TaskSummaryVO {
    private String id;
    private String name;
    private Long scriptId;
    private String scriptType;
    private Integer timeoutSeconds;
    private Integer status;
    private Integer totalCount;
    private Integer successCount;
    private Integer failedCount;
    private Long createdBy;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
    private String riskLevel;
    private String approvalStatus;
    private String source;
    private String scriptPreview;

    public static TaskSummaryVO from(Task task) {
        String script = task.getScriptContent();
        String preview = null;
        if (script != null) {
            String firstLine = script.strip().split("\\R", 2)[0];
            preview = firstLine.length() > 120 ? firstLine.substring(0, 120) + "…" : firstLine;
        }
        return TaskSummaryVO.builder()
                .id(task.getId()).name(task.getName()).scriptId(task.getScriptId())
                .scriptType(task.getScriptType()).timeoutSeconds(task.getTimeoutSeconds())
                .status(task.getStatus()).totalCount(task.getTotalCount())
                .successCount(task.getSuccessCount()).failedCount(task.getFailedCount())
                .createdBy(task.getCreatedBy()).startedAt(task.getStartedAt())
                .finishedAt(task.getFinishedAt()).createdAt(task.getCreatedAt())
                .riskLevel(task.getRiskLevel()).approvalStatus(task.getApprovalStatus())
                .source(task.getSource()).scriptPreview(preview).build();
    }
}
