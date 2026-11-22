package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityScriptCoverage;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Immutable fixed script content. Editing produces a new version row; the server computes the
 * content hash, so a preview and an execution always refer to the same bytes.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_script_version",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_script_version_number",
                columnNames = {"finding_id", "kind", "version"}),
        indexes = {
                @Index(name = "idx_hs_script_version_finding", columnList = "finding_id,kind,version"),
                @Index(name = "idx_hs_script_version_active", columnList = "finding_id,kind,active")
        })
public class HostSecurityScriptVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "finding_id", nullable = false, updatable = false)
    private Long findingId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private HostSecurityScriptKind kind;

    @Column(nullable = false, updatable = false)
    private Integer version;

    @Lob
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT", updatable = false)
    private String content;

    @Column(nullable = false, length = 64, updatable = false)
    private String sha256;

    @Column(length = 2000, updatable = false)
    private String purpose;

    @Lob
    @Column(columnDefinition = "MEDIUMTEXT", updatable = false)
    private String preconditions;

    @Lob
    @Column(columnDefinition = "MEDIUMTEXT", updatable = false)
    private String impact;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16, updatable = false)
    private HostSecurityScriptCoverage coverage;

    @Lob
    @Column(name = "result_contract_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    private String resultContractJson;

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(nullable = false)
    private boolean active = true;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
