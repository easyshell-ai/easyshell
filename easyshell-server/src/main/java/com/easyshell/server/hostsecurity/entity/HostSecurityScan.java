package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Admission record for one security investigation. Server-owned fields (actor, session,
 * submission digest, target generations) are written at admission and never taken from a
 * model-supplied parameter.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_scan",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_hs_scan_submission",
                        columnNames = {"actor_user_id", "submission_key_digest"}),
                @UniqueConstraint(name = "uk_hs_scan_active_session", columnNames = "active_session_id"),
                @UniqueConstraint(name = "uk_hs_scan_active_schedule", columnNames = "active_schedule_key")
        },
        indexes = {
                @Index(name = "idx_hs_scan_status_created", columnList = "status,created_at"),
                @Index(name = "idx_hs_scan_actor_created", columnList = "actor_user_id,created_at"),
                @Index(name = "idx_hs_scan_session", columnList = "ai_session_id"),
                @Index(name = "idx_hs_scan_scheduled", columnList = "scheduled_task_id,status"),
                @Index(name = "idx_hs_scan_ai_run", columnList = "ai_run_id"),
                @Index(name = "idx_hs_scan_ai_turn", columnList = "ai_turn_id")
        })
public class HostSecurityScan extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "scan_type", nullable = false, length = 16, updatable = false)
    private HostSecurityScanType scanType;

    @Column(name = "actor_user_id", nullable = false, updatable = false)
    private Long actorUserId;

    /** Stable one-scan-per-session binding used by the AI context; not a model parameter. */
    @Column(name = "ai_session_id", nullable = false, length = 64, updatable = false)
    private String aiSessionId;

    /** Null once the scan reaches a terminal state; unique while an admission is active. */
    @Column(name = "active_session_id", length = 64)
    private String activeSessionId;

    @Setter(AccessLevel.NONE)
    @Column(name = "first_ai_run_id", length = 64)
    private String firstAiRunId;

    @Setter(AccessLevel.NONE)
    @Column(name = "first_ai_turn_id", length = 64)
    private String firstAiTurnId;

    /** Called only by initial admission, never by a retry or lifecycle projection. */
    public void recordFirstAttempt() {
        if (firstAiRunId != null || firstAiTurnId != null || aiRunId == null || aiRunId.isBlank()
                || aiTurnId == null || aiTurnId.isBlank() || status != HostSecurityScanStatus.RUNNING) {
            throw new IllegalStateException("Invalid initial investigation attempt");
        }
        firstAiRunId = aiRunId;
        firstAiTurnId = aiTurnId;
    }

    /** Latest AI chat run bound to this investigation; null when registered but not yet started. */
    @Column(name = "ai_run_id", length = 64)
    private String aiRunId;

    /** Authoritative user-visible turn; ai_run_id is the concrete attempt inside it. */
    @Column(name = "ai_turn_id", length = 64)
    private String aiTurnId;

    @Column(name = "submission_key_digest", nullable = false, length = 64, updatable = false)
    private String submissionKeyDigest;

    @Column(name = "request_digest", nullable = false, length = 64, updatable = false)
    private String requestDigest;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private HostSecurityScanStatus status = HostSecurityScanStatus.PENDING;

    @Column(nullable = false, length = 32)
    private String coverage = "NOT_STARTED";

    @Lob
    @Column(name = "ai_summary", columnDefinition = "MEDIUMTEXT")
    private String aiSummary;

    @Lob
    @Column(name = "request_snapshot_json", nullable = false, columnDefinition = "MEDIUMTEXT", updatable = false)
    private String requestSnapshotJson;

    @Lob
    @Column(name = "definition_snapshot_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    private String definitionSnapshotJson;

    @Column(name = "scheduled_task_id")
    private Long scheduledTaskId;

    /** Stable ai_schedule_occurrence id (text) for scheduled scans; null for manual scans. */
    @Column(name = "occurrence_id", length = 64)
    private String occurrenceId;

    /** Non-null only while this scheduled plan has a PENDING/RUNNING/WAITING scan. */
    @Column(name = "active_schedule_key", length = 64)
    private String activeScheduleKey;

    @Column(name = "report_state", length = 24)
    private String reportState;

    @Column(name = "notification_state", length = 24)
    private String notificationState;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @Version
    @Column(nullable = false)
    private Long version;
}
