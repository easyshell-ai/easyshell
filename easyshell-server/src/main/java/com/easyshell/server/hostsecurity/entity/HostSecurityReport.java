package com.easyshell.server.hostsecurity.entity;

import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * One immutable report snapshot for a scan. (scan_id, report_version) is the only version
 * guard: a supplemental report adds a new row and never rewrites an old snapshot or PDF hash.
 * Full logs, scripts and credentials are deliberately not stored here.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_security_report",
        uniqueConstraints = @UniqueConstraint(name = "uk_hs_report_version",
                columnNames = {"scan_id", "report_version"}),
        indexes = {
                @Index(name = "idx_hs_report_scan_created", columnList = "scan_id,created_at"),
                @Index(name = "idx_hs_report_status", columnList = "status,created_at")
        })
public class HostSecurityReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "scan_id", nullable = false, updatable = false)
    private Long scanId;

    @Column(name = "report_version", nullable = false, updatable = false)
    private int reportVersion;

    @Lob
    @Column(name = "snapshot_json", nullable = false, columnDefinition = "MEDIUMTEXT", updatable = false)
    private String snapshotJson;

    @Column(name = "snapshot_sha256", nullable = false, length = 64, updatable = false)
    private String snapshotSha256;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private HostSecurityReportStatus status = HostSecurityReportStatus.PENDING;

    @Column(name = "file_key", length = 191)
    private String fileKey;

    @Column(name = "pdf_sha256", length = 64)
    private String pdfSha256;

    @Column(nullable = false, length = 64)
    private String mime = "application/pdf";

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "renderer_version", nullable = false, length = 32, updatable = false)
    private String rendererVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "generated_at")
    private LocalDateTime generatedAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @PrePersist
    void prePersist() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (mime == null || mime.isBlank()) mime = "application/pdf";
    }
}
