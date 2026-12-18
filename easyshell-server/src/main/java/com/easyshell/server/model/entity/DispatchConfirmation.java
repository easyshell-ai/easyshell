package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.LocalDateTime;

/** Immutable intent plus a personal decision and one dispatch consumption. Permanently retained. */
@Entity
@Table(name = "dispatch_confirmation", indexes = {
        @Index(name = "idx_dispatch_confirmation_expiry", columnList = "status,expires_at")
}, uniqueConstraints = {
        @UniqueConstraint(name = "uk_dispatch_confirmation_pending", columnNames = "pending_task_id"),
        @UniqueConstraint(name = "uk_dispatch_confirmation_task", columnNames = "dispatched_task_id")
})
@Getter
@Setter
@NoArgsConstructor
public class DispatchConfirmation {
    @Id @Column(length = 64) private String id;
    @Column(name = "pending_task_id", nullable = false, length = 64) private String pendingTaskId;
    @Column(name = "submitted_by", nullable = false) private Long submittedBy;
    @Column(name = "submitted_username", nullable = false, length = 64) private String submittedUsername;
    @Column(nullable = false, length = 32) private String source;
    @Column(name = "script_type", nullable = false, length = 32) private String scriptType;
    @Lob @Column(name = "final_script", nullable = false, columnDefinition = "MEDIUMTEXT") private String finalScript;
    @Lob @Column(name = "targets_json", nullable = false, columnDefinition = "MEDIUMTEXT") private String targetsJson;
    @Lob @Column(name = "script_preview", nullable = false, columnDefinition = "MEDIUMTEXT") private String scriptPreview;
    @Column(name = "timeout_seconds", nullable = false) private Integer timeoutSeconds;
    @Column(name = "intent_hmac", nullable = false, length = 64) private String intentHmac;
    @Column(name = "signature_version", nullable = false, updatable = false) private Integer signatureVersion = 1;
    @Lob @Column(name = "provenance_json", columnDefinition = "MEDIUMTEXT", updatable = false) private String provenanceJson;
    @Column(name = "risk_level", nullable = false, length = 16) private String riskLevel;
    @Column(nullable = false, length = 16) private String status;
    @Column(name = "created_at", nullable = false) private LocalDateTime createdAt;
    @Column(name = "expires_at", nullable = false) private LocalDateTime expiresAt;
    @Column(name = "decided_by") private Long decidedBy;
    @Column(name = "decided_at") private LocalDateTime decidedAt;
    @Column(name = "consumed_at") private LocalDateTime consumedAt;
    @Column(name = "dispatched_task_id", length = 64) private String dispatchedTaskId;
    @Column(name = "approved_collector_rule_id") private Long approvedCollectorRuleId;
    @Version @Column(nullable = false) private Integer version = 0;
}
