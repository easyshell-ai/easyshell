-- H-4 immutable report snapshots and rendered PDF metadata.
-- Shared physical definition with db/migration/V1_2_56; the report snapshot is the only
-- persisted evidence copy, so full logs, scripts and credentials must never be added here.
CREATE TABLE host_security_report (
    id BIGINT NOT NULL AUTO_INCREMENT,
    scan_id BIGINT NOT NULL,
    report_version INT NOT NULL,
    snapshot_json MEDIUMTEXT NOT NULL,
    snapshot_sha256 CHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    file_key VARCHAR(191) NULL,
    pdf_sha256 CHAR(64) NULL,
    mime VARCHAR(64) NOT NULL DEFAULT 'application/pdf',
    size_bytes BIGINT NULL,
    renderer_version VARCHAR(32) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    generated_at TIMESTAMP(6) NULL,
    last_error VARCHAR(500) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_report_version UNIQUE (scan_id, report_version),
    CONSTRAINT fk_hs_report_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_report_version CHECK (report_version > 0),
    CONSTRAINT ck_hs_report_status CHECK (status IN ('PENDING','RENDERING','READY','FAILED','UNKNOWN')),
    CONSTRAINT ck_hs_report_size CHECK (size_bytes IS NULL OR size_bytes > 0)
);
CREATE INDEX idx_hs_report_scan_created ON host_security_report (scan_id, created_at);
CREATE INDEX idx_hs_report_status ON host_security_report (status, created_at);
