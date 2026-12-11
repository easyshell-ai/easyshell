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
@Table(name = "workflow_run", uniqueConstraints = {
    @UniqueConstraint(name = "uk_wfr_idem", columnNames = {"started_by", "idempotency_key"})
}, indexes = {
    @Index(name = "idx_wfr_workflow", columnList = "workflow_id"),
    @Index(name = "idx_wfr_status", columnList = "status"),
    @Index(name = "idx_wfr_started_at", columnList = "started_at"),
    @Index(name = "idx_wfr_owner_heartbeat", columnList = "owner_instance, heartbeat_at")
})
public class WorkflowRun extends BaseEntity {

    @Id
    @Column(length = 64)
    private String id;

    /** Application-level reference to workflow.id, with no foreign key. */
    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    /** Application-level reference to an immutable workflow_version.id for reproducibility, without a foreign key. */
    @Column(name = "version_id", nullable = false)
    private Long versionId;

    @Column(name = "version_no", nullable = false)
    private Integer versionNo;

    /**
     * Trigger types: manual, scheduled (M2), and replay (M3).
     */
    @Column(name = "trigger_type", nullable = false, length = 16)
    private String triggerType = "manual";

    /**
     * A pending or queued run can start running, suspend in waiting, and resume.
     * Terminal outcomes are succeeded, failed, cancelled, and timeout. Interrupted runs
     * can be adopted in M2 or marked failed when M1 abandons them.
     */
    @Column(nullable = false, length = 16)
    private String status = "pending";

    /** Complete trigger input snapshot, excluding the full rendered script (§7.2.1). */
    @Lob
    @Column(name = "input_json", columnDefinition = "MEDIUMTEXT")
    private String inputJson;

    @Lob
    @Column(name = "output_json", columnDefinition = "MEDIUMTEXT")
    private String outputJson;

    @Column(name = "error_message", length = 1024)
    private String errorMessage;

    /** Complete scalar-variable snapshot at the end of a wave. Above 512 KB, truncate it and set variablesTruncated. */
    @Lob
    @Column(name = "variables_json", columnDefinition = "MEDIUMTEXT")
    private String variablesJson;

    /** Set when the variable snapshot is truncated. Treat truncated variables as absent (G-10). */
    @Column(name = "variables_truncated", nullable = false)
    private Boolean variablesTruncated = false;

    /** Current wave's active nodeKeys, stored as a 512-character snapshot for the monitor. */
    @Column(name = "current_nodes", length = 512)
    private String currentNodes;

    /** Cancellation flag. Propagate the request at the next checkpoint (B10). */
    @Column(name = "cancel_requested", nullable = false)
    private Boolean cancelRequested = false;

    /** Identifier of the single executor, used to detect another active instance at M1 startup (G-20). */
    @Column(name = "owner_instance", length = 128)
    private String ownerInstance;

    @Column(name = "heartbeat_at")
    private LocalDateTime heartbeatAt;

    /** Idempotency key scoped by started_by via uk_wfr_idem. Repeated triggers return the first run ID. */
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    /** Snapshot the risk rule sets when the run starts. Do not store CommandRisk records here (SF-17). */
    @Lob
    @Column(name = "risk_snapshot_json", columnDefinition = "MEDIUMTEXT")
    private String riskSnapshotJson;

    @Column(name = "started_by")
    private Long startedBy;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Column(name = "duration_ms")
    private Long durationMs;
}
