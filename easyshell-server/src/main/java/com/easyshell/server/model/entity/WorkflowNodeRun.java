package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "workflow_node_run", uniqueConstraints = {
    @UniqueConstraint(name = "uk_node_run", columnNames = {"run_id", "node_key", "attempt"})
}, indexes = {
    @Index(name = "idx_wnr_run", columnList = "run_id"),
    @Index(name = "idx_wnr_status", columnList = "status"),
    @Index(name = "idx_wnr_task", columnList = "task_id")
})
public class WorkflowNodeRun extends BaseEntity {

    @Id
    @Column(length = 64)
    private String id;

    /** Application-level reference to workflow_run.id, with no foreign key. */
    @Column(name = "run_id", nullable = false, length = 64)
    private String runId;

    /** Must match ^[a-z][a-z0-9_]{0,63}$ and differ from outputVar, or publication fails validation. */
    @Column(name = "node_key", nullable = false, length = 64)
    private String nodeKey;

    /** start / script-exec / transform / condition / ai-analyze / llm / classifier / code / approval / notify / wait / end */
    @Column(name = "node_type", nullable = false, length = 32)
    private String nodeType;

    /** Start at one and increment on each retry. uk_node_run prevents concurrent attempt claims (MF-10). */
    @Column(nullable = false)
    private Integer attempt = 1;

    /**
     * State transitions: pending to running, then succeeded, failed, skipped, cancelled,
     * or timeout. An approval may suspend a running node in waiting and later resume it.
     */
    @Column(nullable = false, length = 16)
    private String status = "pending";

    /** Rendered parameter values and rawParams declarations, without the full rendered script (MF-13). */
    @Lob
    @Column(name = "input_json", columnDefinition = "MEDIUMTEXT")
    private String inputJson;

    @Lob
    @Column(name = "output_json", columnDefinition = "MEDIUMTEXT")
    private String outputJson;

    /** SHA-256 of the content bytes; when truncated, hash the retained 8192-byte representation (MF-13). */
    @Column(name = "output_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String outputSha256;

    @Column(name = "preview_sha256", length = 64, columnDefinition = "CHAR(64)")
    private String previewSha256;

    /** Names of parameters declared raw:true, for audit. */
    @Column(name = "raw_params", length = 256)
    private String rawParams;

    /** Artifact handles for large output. Always empty in M1; intended for M2. */
    @Column(name = "artifact_ids", length = 512)
    private String artifactIds;

    /** Terminal outcome code. Historical rows without structured evidence remain null. */
    @Column(name = "error_code", length = 128)
    private String errorCode;

    @Column(name = "error_message", length = 1024)
    private String errorMessage;

    @Column(name = "warning_message", length = 1024)
    private String warningMessage;

    /** Snapshot of agent ID to Agent.agentVersion at dispatch, stored without changing the Job table (B12). */
    @Lob
    @Column(name = "agent_versions", columnDefinition = "MEDIUMTEXT")
    private String agentVersions;

    /** Whether cancellation was delivered to the agent. Pre-1.2.x agents had no cancellation message (X4). */
    @Column(name = "cancel_delivered", nullable = false)
    private Boolean cancelDelivered = false;

    /** Application-level task.id reference, without a foreign key. script-exec uses the task created by createAndDispatch. */
    @Column(name = "task_id", length = 64)
    private String taskId;

    /** Application-level workflow_approval.id reference, filled when an approval node suspends. */
    @Column(name = "approval_id")
    private Long approvalId;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Column(name = "duration_ms")
    private Long durationMs;
}
