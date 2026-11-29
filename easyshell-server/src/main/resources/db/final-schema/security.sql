-- H-1 host security foundation. Five minimal tables; no scripts, reports or notifications yet.
-- Findings are keyed by the frozen installation generation so generations never merge.
CREATE TABLE host_security_scan (
    id BIGINT NOT NULL AUTO_INCREMENT,
    scan_type VARCHAR(16) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    ai_session_id VARCHAR(64) NOT NULL,
    active_session_id VARCHAR(64) NULL,
    submission_key_digest CHAR(64) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    coverage VARCHAR(32) NOT NULL DEFAULT 'NOT_STARTED',
    request_snapshot_json MEDIUMTEXT NOT NULL,
    definition_snapshot_json MEDIUMTEXT NULL,
    scheduled_task_id BIGINT NULL,
    occurrence_id BIGINT NULL,
    report_state VARCHAR(24) NULL,
    notification_state VARCHAR(24) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    started_at TIMESTAMP(6) NULL,
    finished_at TIMESTAMP(6) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_scan_submission UNIQUE (actor_user_id, submission_key_digest),
    CONSTRAINT uk_hs_scan_active_session UNIQUE (active_session_id),
    CONSTRAINT ck_hs_scan_type CHECK (scan_type IN ('MANUAL','SCHEDULED')),
    CONSTRAINT ck_hs_scan_status CHECK (status IN ('PENDING','RUNNING','WAITING','COMPLETED','PARTIAL','FAILED','CANCELLED')),
    CONSTRAINT ck_hs_scan_version CHECK (version >= 0)
);
CREATE INDEX idx_hs_scan_status_created ON host_security_scan (status, created_at);
CREATE INDEX idx_hs_scan_actor_created ON host_security_scan (actor_user_id, created_at);
CREATE INDEX idx_hs_scan_session ON host_security_scan (ai_session_id);

CREATE TABLE host_security_scan_target (
    scan_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    state VARCHAR(24) NOT NULL DEFAULT 'PENDING',
    last_task_id VARCHAR(64) NULL,
    last_seen_at TIMESTAMP(6) NULL,
    PRIMARY KEY (scan_id, agent_id, generation),
    CONSTRAINT uk_hs_scan_target_agent UNIQUE (scan_id, agent_id),
    CONSTRAINT fk_hs_scan_target_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_scan_target_generation CHECK (generation > 0),
    CONSTRAINT ck_hs_scan_target_state CHECK (state IN ('PENDING','RUNNING','COMPLETED','FAILED','WAITING','CANCELLED'))
);
CREATE INDEX idx_hs_scan_target_identity ON host_security_scan_target (agent_id, generation, scan_id);

CREATE TABLE host_security_finding (
    id BIGINT NOT NULL AUTO_INCREMENT,
    fingerprint CHAR(64) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    asset_key VARCHAR(191) NULL,
    location VARCHAR(512) NULL,
    severity VARCHAR(16) NOT NULL,
    type VARCHAR(32) NOT NULL,
    confidence VARCHAR(16) NOT NULL,
    disposition VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    title VARCHAR(255) NOT NULL,
    description MEDIUMTEXT NULL,
    attack_scenario MEDIUMTEXT NULL,
    verification_json MEDIUMTEXT NULL,
    remediation_json MEDIUMTEXT NULL,
    references_json MEDIUMTEXT NULL,
    first_seen_at TIMESTAMP(6) NOT NULL,
    last_seen_at TIMESTAMP(6) NOT NULL,
    resolved_at TIMESTAMP(6) NULL,
    accepted_until TIMESTAMP(6) NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NULL DEFAULT CURRENT_TIMESTAMP(6),
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_finding_generation_fingerprint UNIQUE (agent_id, generation, fingerprint),
    CONSTRAINT ck_hs_finding_generation CHECK (generation > 0),
    CONSTRAINT ck_hs_finding_severity CHECK (severity IN ('HIGH','MEDIUM','LOW')),
    CONSTRAINT ck_hs_finding_type CHECK (type IN ('VULNERABILITY','CONFIGURATION','SUSPICIOUS_BEHAVIOR','EXPOSURE','INFORMATION')),
    CONSTRAINT ck_hs_finding_confidence CHECK (confidence IN ('CONFIRMED','LIKELY','NEEDS_REVIEW')),
    CONSTRAINT ck_hs_finding_disposition CHECK (disposition IN ('OPEN','ACKNOWLEDGED','ACCEPTED','FALSE_POSITIVE','RESOLVED','REOPENED','NEEDS_REVIEW')),
    CONSTRAINT ck_hs_finding_acceptance CHECK (accepted_until IS NULL OR disposition = 'ACCEPTED'),
    CONSTRAINT ck_hs_finding_version CHECK (version >= 0)
);
CREATE INDEX idx_hs_finding_disposition_severity ON host_security_finding (disposition, severity, last_seen_at);
CREATE INDEX idx_hs_finding_host ON host_security_finding (agent_id, generation);
CREATE INDEX idx_hs_finding_last_seen ON host_security_finding (last_seen_at);

CREATE TABLE host_security_observation (
    id BIGINT NOT NULL AUTO_INCREMENT,
    finding_id BIGINT NOT NULL,
    scan_id BIGINT NULL,
    source VARCHAR(16) NOT NULL,
    task_id VARCHAR(64) NULL,
    job_id VARCHAR(64) NULL,
    session_id VARCHAR(64) NULL,
    tool_call_id VARCHAR(128) NULL,
    evidence_summary MEDIUMTEXT NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    received_at TIMESTAMP(6) NOT NULL,
    late BOOLEAN NOT NULL DEFAULT FALSE,
    finding_revision BIGINT NOT NULL,
    result_code SMALLINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT fk_hs_observation_finding FOREIGN KEY (finding_id) REFERENCES host_security_finding (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_hs_observation_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_observation_source CHECK (source IN ('AI','VERIFY','USER','SYSTEM')),
    CONSTRAINT ck_hs_observation_result CHECK (result_code IS NULL OR result_code IN (0,1,2)),
    CONSTRAINT ck_hs_observation_revision CHECK (finding_revision >= 0)
);
CREATE INDEX idx_hs_obs_finding_received ON host_security_observation (finding_id, received_at);
CREATE INDEX idx_hs_obs_scan ON host_security_observation (scan_id);

CREATE TABLE host_security_state_event (
    id BIGINT NOT NULL AUTO_INCREMENT,
    finding_id BIGINT NOT NULL,
    from_disposition VARCHAR(24) NULL,
    to_disposition VARCHAR(24) NOT NULL,
    actor_user_id BIGINT NULL,
    source VARCHAR(16) NOT NULL,
    reason VARCHAR(2000) NULL,
    expected_version BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT fk_hs_state_finding FOREIGN KEY (finding_id) REFERENCES host_security_finding (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_state_from CHECK (from_disposition IS NULL OR from_disposition IN ('OPEN','ACKNOWLEDGED','ACCEPTED','FALSE_POSITIVE','RESOLVED','REOPENED','NEEDS_REVIEW')),
    CONSTRAINT ck_hs_state_to CHECK (to_disposition IN ('OPEN','ACKNOWLEDGED','ACCEPTED','FALSE_POSITIVE','RESOLVED','REOPENED','NEEDS_REVIEW')),
    CONSTRAINT ck_hs_state_source CHECK (source IN ('AI','VERIFY','USER','SYSTEM')),
    CONSTRAINT ck_hs_state_version CHECK (expected_version IS NULL OR expected_version >= 0)
);
CREATE INDEX idx_hs_event_finding_created ON host_security_state_event (finding_id, created_at);
