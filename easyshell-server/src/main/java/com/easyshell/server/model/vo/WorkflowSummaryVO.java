package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Workflow;
import java.time.LocalDateTime;

/** List statistics are read from run history, never the legacy workflow counters. */
public record WorkflowSummaryVO(Long id, String name, String description, String category,
                                String status, String visibility, String source, Long createdBy,
                                Long currentVersionId, Integer currentVersion,
                                long runCount, long successCount, long failedCount,
                                long cancelledCount, long timeoutCount, long runningCount, long unknownCount,
                                LocalDateTime lastRunAt, LocalDateTime createdAt, LocalDateTime updatedAt) {
    public static WorkflowSummaryVO from(Workflow workflow, long total, long succeeded, long failed,
                                         long cancelled, long timeout, long running, long unknown, LocalDateTime lastRunAt) {
        return new WorkflowSummaryVO(workflow.getId(), workflow.getName(), workflow.getDescription(),
                workflow.getCategory(), workflow.getStatus(), workflow.getVisibility(), workflow.getSource(),
                workflow.getCreatedBy(), workflow.getCurrentVersionId(), workflow.getCurrentVersion(),
                total, succeeded, failed, cancelled, timeout, running, unknown, lastRunAt,
                workflow.getCreatedAt(), workflow.getUpdatedAt());
    }
}
