ALTER TABLE host_security_scan ADD COLUMN ai_summary MEDIUMTEXT NULL;
CREATE TABLE host_security_edit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    scan_id BIGINT NOT NULL,
    finding_id BIGINT NULL,
    actor_user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    tool_call_id VARCHAR(128) NULL,
    edit_kind VARCHAR(24) NOT NULL,
    previous_version BIGINT NULL,
    current_version BIGINT NULL,
    reason VARCHAR(1000) NOT NULL,
    before_json MEDIUMTEXT NULL,
    after_json MEDIUMTEXT NOT NULL,
    created_epoch_ms BIGINT NOT NULL
);
CREATE INDEX idx_hs_edit_scan ON host_security_edit(scan_id, id);
CREATE INDEX idx_hs_edit_finding ON host_security_edit(finding_id, id);
