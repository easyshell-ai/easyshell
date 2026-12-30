package com.easyshell.server.model.vo;

import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Objects;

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
    public record SignedIntent(String provenanceJson, String riskLevel) {}

    public record Confirmation(String id, String status, String dispatchedTaskId,
                               java.time.LocalDateTime expiresAt, boolean confirmable,
                               Long submittedBy,
                               List<com.easyshell.server.model.dto.TaskTargetSnapshot.Target> targets,
                               Integer timeoutSeconds, String scriptPreview, String source, Collector collector,
                               @JsonIgnore SignedIntent intent) {
        public Confirmation {
            targets = targets == null ? null : List.copyOf(targets);
        }

        public boolean matches(Task task) {
            return matches(task.getCreatedBy(), task.getSource(), task.getRiskLevel(), task.getProvenanceJson());
        }

        public boolean matches(Long actor, String taskSource, String risk, String provenance) {
            return intent != null && submittedBy != null && submittedBy.equals(actor)
                    && source != null && source.equals(taskSource) && intent.riskLevel() != null
                    && intent.riskLevel().equals(risk) && Objects.equals(intent.provenanceJson(), provenance);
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
