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
@Table(name = "workflow_approval", indexes = {
    @Index(name = "idx_appr_run", columnList = "run_id"),
    @Index(name = "idx_appr_status", columnList = "status"),
    @Index(name = "idx_appr_expires", columnList = "expires_at")
})
public class WorkflowApproval extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Application-level reference to workflow_run.id, with no foreign key. */
    @Column(name = "run_id", nullable = false, length = 64)
    private String runId;

    @Column(name = "node_key", nullable = false, length = 64)
    private String nodeKey;

    @Column(name = "node_type", nullable = false, length = 32)
    private String nodeType;

    @Column(nullable = false, length = 256)
    private String title;

    /** Immutable snapshot rendered once at creation and left unchanged at decision time (§7.1.2). */
    @Lob
    @Column(name = "detail_json", columnDefinition = "MEDIUMTEXT")
    private String detailJson;

    @Column(name = "risk_level", length = 16)
    private String riskLevel;

    /** Store matched patterns only; never store the original command text (B2 #13 / C-9). */
    @Column(name = "risk_matches", length = 1024)
    private String riskMatches;

    /**
     * pending -> approved | rejected | timeout | cancelled
     */
    @Column(nullable = false, length = 16)
    private String status = "pending";

    @Column(name = "approver_role", nullable = false, length = 32)
    private String approverRole = "ADMIN";

    @Column(name = "decided_by")
    private Long decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @Column(name = "decision_comment", length = 512)
    private String decisionComment;

    /** WorkflowWatchdog marks it timed out after 86,400 seconds by default. The node's timeoutSec can override this. */
    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    /** Optimistic lock used by the conditional decision update. A duplicate decision affects zero rows. */
    @Version
    @Column(nullable = false)
    private Integer version = 0;
}
