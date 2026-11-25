package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Deterministic risk record for one frozen host generation. The unique key includes the
 * generation so findings from two installation identities can never be merged.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_finding",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_finding_generation_fingerprint",
                columnNames = {"agent_id", "generation", "fingerprint"}),
        indexes = {
                @Index(name = "idx_hs_finding_disposition_severity",
                        columnList = "disposition,severity,last_seen_at"),
                @Index(name = "idx_hs_finding_host", columnList = "agent_id,generation"),
                @Index(name = "idx_hs_finding_last_seen", columnList = "last_seen_at")
        })
public class HostSecurityFinding extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64, updatable = false)
    private String fingerprint;

    @Column(name = "agent_id", nullable = false, length = 64, updatable = false)
    private String agentId;

    @Column(nullable = false, updatable = false)
    private Long generation;

    @Column(name = "asset_key", length = 191)
    private String assetKey;

    @Column(length = 512)
    private String location;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private HostSecuritySeverity severity;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private HostSecurityFindingType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private HostSecurityConfidence confidence;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private HostSecurityDisposition disposition = HostSecurityDisposition.OPEN;

    @Column(nullable = false, length = 255)
    private String title;

    @Lob
    @Column(columnDefinition = "MEDIUMTEXT")
    private String description;

    @Lob
    @Column(name = "attack_scenario", columnDefinition = "MEDIUMTEXT")
    private String attackScenario;

    @Lob
    @Column(name = "severity_rationale", columnDefinition = "MEDIUMTEXT")
    private String severityRationale;

    @Lob
    @Column(name = "verification_json", columnDefinition = "MEDIUMTEXT")
    private String verificationJson;

    @Lob
    @Column(name = "remediation_json", columnDefinition = "MEDIUMTEXT")
    private String remediationJson;

    @Lob
    @Column(name = "references_json", columnDefinition = "MEDIUMTEXT")
    private String referencesJson;

    @Column(name = "first_seen_at", nullable = false)
    private LocalDateTime firstSeenAt;

    @Column(name = "last_seen_at", nullable = false)
    private LocalDateTime lastSeenAt;

    @Column(name = "resolved_at")
    private LocalDateTime resolvedAt;

    @Column(name = "accepted_until")
    private LocalDateTime acceptedUntil;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Version
    @Column(nullable = false)
    private Long version;
}
