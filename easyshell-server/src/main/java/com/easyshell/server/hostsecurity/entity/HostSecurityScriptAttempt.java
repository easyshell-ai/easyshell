package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityScriptApplyState;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptExecutionState;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Binds one frozen script version to the existing task/job/confirmation evidence. The unique
 * (finding_id, idempotency_key) key is the last guard against duplicate clicks; it is not a
 * second dispatch gate and never stores full logs.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_script_attempt",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_script_attempt_idempotency",
                columnNames = {"finding_id", "idempotency_key"}),
        indexes = {
                @Index(name = "idx_hs_script_attempt_finding", columnList = "finding_id,id"),
                @Index(name = "idx_hs_script_attempt_task", columnList = "task_id"),
                @Index(name = "idx_hs_script_attempt_job", columnList = "job_id"),
                @Index(name = "idx_hs_script_attempt_state", columnList = "execution_state,id"),
                @Index(name = "idx_hs_script_attempt_apply", columnList = "apply_state")
        })
public class HostSecurityScriptAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "finding_id", nullable = false, updatable = false)
    private Long findingId;

    @Column(name = "finding_revision", nullable = false, updatable = false)
    private Long findingRevision;

    @Column(name = "script_version_id", nullable = false, updatable = false)
    private Long scriptVersionId;

    @Column(name = "script_sha256", nullable = false, length = 64, updatable = false)
    private String scriptSha256;

    @Column(name = "agent_id", nullable = false, length = 64, updatable = false)
    private String agentId;

    @Column(nullable = false, updatable = false)
    private Long generation;

    @Column(name = "task_id", length = 64)
    private String taskId;

    @Column(name = "job_id", length = 64)
    private String jobId;

    @Column(name = "confirmation_id", length = 64)
    private String confirmationId;

    @Enumerated(EnumType.STRING)
    @Column(name = "execution_state", nullable = false, length = 16)
    private HostSecurityScriptExecutionState executionState = HostSecurityScriptExecutionState.PREPARED;

    @Column(name = "result_code")
    private Integer resultCode;

    @Column(name = "result_summary", length = 4000)
    private String resultSummary;

    @Column(name = "received_at")
    private LocalDateTime receivedAt;

    @Column(name = "applied_at")
    private LocalDateTime appliedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "apply_state", nullable = false, length = 16)
    private HostSecurityScriptApplyState applyState = HostSecurityScriptApplyState.PENDING;

    @Column(name = "idempotency_key", nullable = false, length = 128, updatable = false)
    private String idempotencyKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
