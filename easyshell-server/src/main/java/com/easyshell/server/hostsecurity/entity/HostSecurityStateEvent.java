package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Immutable;

import java.time.LocalDateTime;

/** Append-only disposition history. A current disposition is never the only record. */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Immutable
@Table(name = "host_security_state_event", indexes = {
        @Index(name = "idx_hs_event_finding_created", columnList = "finding_id,created_at")
})
public class HostSecurityStateEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "finding_id", nullable = false, updatable = false)
    private Long findingId;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_disposition", length = 24, updatable = false)
    private HostSecurityDisposition fromDisposition;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_disposition", nullable = false, length = 24, updatable = false)
    private HostSecurityDisposition toDisposition;

    @Column(name = "actor_user_id", updatable = false)
    private Long actorUserId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private HostSecurityObservationSource source;

    @Column(length = 2000, updatable = false)
    private String reason;

    @Column(name = "expected_version", updatable = false)
    private Long expectedVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
