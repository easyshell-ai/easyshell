package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Immutable;

import java.time.LocalDateTime;

/**
 * Append-only evidence observation. The repository deliberately exposes no update/delete
 * operations and Hibernate maps the entity as immutable.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Immutable
@Table(name = "host_security_observation", indexes = {
        @Index(name = "idx_hs_obs_finding_received", columnList = "finding_id,received_at"),
        @Index(name = "idx_hs_obs_scan", columnList = "scan_id")
})
public class HostSecurityObservation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "finding_id", nullable = false, updatable = false)
    private Long findingId;

    @Column(name = "scan_id", updatable = false)
    private Long scanId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private HostSecurityObservationSource source;

    @Column(name = "task_id", length = 64, updatable = false)
    private String taskId;

    @Column(name = "job_id", length = 64, updatable = false)
    private String jobId;

    @Column(name = "session_id", length = 64, updatable = false)
    private String sessionId;

    @Column(name = "tool_call_id", length = 128, updatable = false)
    private String toolCallId;

    @Lob
    @Column(name = "evidence_summary", nullable = false, columnDefinition = "MEDIUMTEXT", updatable = false)
    private String evidenceSummary;

    @Column(name = "observed_at", nullable = false, updatable = false)
    private LocalDateTime observedAt;

    @Column(name = "received_at", nullable = false, updatable = false)
    private LocalDateTime receivedAt;

    @Column(nullable = false, updatable = false)
    private boolean late;

    @Column(name = "finding_revision", nullable = false, updatable = false)
    private Long findingRevision;

    @Column(name = "result_code", updatable = false)
    private Integer resultCode;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
