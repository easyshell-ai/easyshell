-- Host security usability extensions: bind AI run identity on scans and record AI severity rationale on findings.
-- Existing rows retain NULL values without fabricating historical runs or rationales.
ALTER TABLE host_security_scan ADD COLUMN ai_run_id VARCHAR(64) NULL;
CREATE INDEX idx_hs_scan_ai_run ON host_security_scan (ai_run_id);

ALTER TABLE host_security_finding ADD COLUMN severity_rationale MEDIUMTEXT NULL;
