package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskDetailVO {

    public TaskDetailVO(Task task, List<Job> jobs, WorkflowSource workflowSource) {
        this.task = task;
        this.jobs = jobs;
        this.workflowSource = workflowSource;
    }

    private Task task;
    private List<Job> jobs;
    private WorkflowSource workflowSource;

    private Confirmation confirmation;

    public record Collector(String ruleName, int intervalSeconds) {}
    public record RepairIntent(String sessionId, String riskLevel) {}

    public record Confirmation(String id, String status, String dispatchedTaskId,
                               java.time.LocalDateTime expiresAt, boolean confirmable,
                               Long submittedBy,
                               List<com.easyshell.server.model.dto.TaskTargetSnapshot.Target> targets,
                               Integer timeoutSeconds, String scriptPreview, String source, Collector collector,
                               @JsonIgnore RepairIntent repairIntent) {
        public Confirmation {
            targets = targets == null ? null : List.copyOf(targets);
        }

        public Confirmation(String id, String status, String dispatchedTaskId,
                            java.time.LocalDateTime expiresAt, boolean confirmable, Long submittedBy,
                            List<com.easyshell.server.model.dto.TaskTargetSnapshot.Target> targets,
                            Integer timeoutSeconds, String scriptPreview) {
            this(id, status, dispatchedTaskId, expiresAt, confirmable, submittedBy, targets, timeoutSeconds,
                    scriptPreview, null, null, null);
        }

        public Confirmation(String id, String status, String dispatchedTaskId,
                            java.time.LocalDateTime expiresAt, boolean confirmable) {
            this(id, status, dispatchedTaskId, expiresAt, confirmable, null, null, null, null);
        }
    }

    public record WorkflowSource(String runId, String nodeKey, Integer attempt) {}
}
