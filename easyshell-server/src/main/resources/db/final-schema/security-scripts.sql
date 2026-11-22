-- H-2 fixed security scripts. A version is immutable; a new version always gets the next
-- (finding_id, kind, version) number. Attempts reference the existing task/job/confirmation
-- chain and never duplicate full output or act as a second dispatch gate.
CREATE TABLE host_security_script_version (
    id BIGINT NOT NULL AUTO_INCREMENT,
    finding_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    version INT NOT NULL,
    content MEDIUMTEXT NOT NULL,
    sha256 CHAR(64) NOT NULL,
    purpose VARCHAR(2000) NULL,
    preconditions MEDIUMTEXT NULL,
    impact MEDIUMTEXT NULL,
    coverage VARCHAR(16) NOT NULL,
    result_contract_json MEDIUMTEXT NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_script_version_number UNIQUE (finding_id, kind, version),
    CONSTRAINT fk_hs_script_version_finding FOREIGN KEY (finding_id)
        REFERENCES host_security_finding (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_script_kind CHECK (kind IN ('VERIFY','REMEDIATE')),
    CONSTRAINT ck_hs_script_coverage CHECK (coverage IN ('FINDING','SYMPTOM')),
    CONSTRAINT ck_hs_script_version CHECK (version > 0)
);
CREATE INDEX idx_hs_script_version_finding ON host_security_script_version (finding_id, kind, version);
CREATE INDEX idx_hs_script_version_active ON host_security_script_version (finding_id, kind, active);

CREATE TABLE host_security_script_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT,
    finding_id BIGINT NOT NULL,
    finding_revision BIGINT NOT NULL,
    script_version_id BIGINT NOT NULL,
    script_sha256 CHAR(64) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    task_id VARCHAR(64) NULL,
    job_id VARCHAR(64) NULL,
    confirmation_id VARCHAR(64) NULL,
    execution_state VARCHAR(16) NOT NULL DEFAULT 'PREPARED',
    result_code SMALLINT NULL,
    result_summary VARCHAR(4000) NULL,
    received_at TIMESTAMP(6) NULL,
    applied_at TIMESTAMP(6) NULL,
    apply_state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    idempotency_key VARCHAR(128) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_script_attempt_idempotency UNIQUE (finding_id, idempotency_key),
    CONSTRAINT fk_hs_script_attempt_finding FOREIGN KEY (finding_id)
        REFERENCES host_security_finding (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_hs_script_attempt_version FOREIGN KEY (script_version_id)
        REFERENCES host_security_script_version (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_script_attempt_state CHECK (execution_state IN ('PREPARED','DISPATCHED','UNKNOWN','COMPLETED','FAILED')),
    CONSTRAINT ck_hs_script_attempt_apply CHECK (apply_state IN ('PENDING','APPLIED','LATE','CONFLICT','REJECTED')),
    CONSTRAINT ck_hs_script_attempt_result CHECK (result_code IS NULL OR result_code IN (0,1,2)),
    CONSTRAINT ck_hs_script_attempt_revision CHECK (finding_revision >= 0),
    CONSTRAINT ck_hs_script_attempt_generation CHECK (generation > 0)
);
CREATE INDEX idx_hs_script_attempt_finding ON host_security_script_attempt (finding_id, id);
CREATE INDEX idx_hs_script_attempt_task ON host_security_script_attempt (task_id);
CREATE INDEX idx_hs_script_attempt_job ON host_security_script_attempt (job_id);
CREATE INDEX idx_hs_script_attempt_state ON host_security_script_attempt (execution_state, id);
CREATE INDEX idx_hs_script_attempt_apply ON host_security_script_attempt (apply_state);
