package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityNotificationStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Durable per-event/per-channel notification fact. The unique (dedupe_key, channel) key is
 * the only delivery guard: a repeated event or replay sees the existing row and never pushes
 * again. Only a bounded summary is stored here; full findings, scripts and logs stay in their
 * own controlled records.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_notification",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_notification_dedupe",
                columnNames = {"dedupe_key", "channel"}),
        indexes = {
                @Index(name = "idx_hs_notification_scan", columnList = "scan_id,created_at"),
                @Index(name = "idx_hs_notification_event", columnList = "event_id"),
                @Index(name = "idx_hs_notification_status", columnList = "status,created_at")
        })
public class HostSecurityNotification {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 128, updatable = false)
    private String eventId;

    @Column(name = "scan_id", updatable = false)
    private Long scanId;

    @Column(name = "finding_id", updatable = false)
    private Long findingId;

    @Enumerated(EnumType.STRING)
    @Column(name = "severity", nullable = false, length = 16, updatable = false)
    private HostSecuritySeverity severity;

    @Column(name = "event_type", nullable = false, length = 32, updatable = false)
    private String eventType;

    @Column(name = "channel", nullable = false, length = 32, updatable = false)
    private String channel;

    @Column(name = "dedupe_key", nullable = false, length = 191, updatable = false)
    private String dedupeKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private HostSecurityNotificationStatus status = HostSecurityNotificationStatus.PENDING;

    @Column(name = "attempt", nullable = false)
    private int attempt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "sent_at")
    private LocalDateTime sentAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "delivery_receipt_json", columnDefinition = "TEXT")
    private String deliveryReceiptJson;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
