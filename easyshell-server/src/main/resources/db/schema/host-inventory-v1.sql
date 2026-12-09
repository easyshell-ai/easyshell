CREATE TABLE host_inventory_run (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    task_id VARCHAR(64) NOT NULL UNIQUE,
    job_id VARCHAR(64) NOT NULL UNIQUE,
    evidence_ref VARCHAR(64) NOT NULL,
    status VARCHAR(12) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    deadline_at DATETIME(6) NOT NULL,
    finished_at DATETIME(6),
    receipt_id VARCHAR(64),
    sections_json MEDIUMTEXT,
    CONSTRAINT fk_inventory_run_job FOREIGN KEY (job_id, task_id, agent_id, generation)
        REFERENCES job (id, task_id, agent_id, target_generation),
    CONSTRAINT ck_inventory_run_identity CHECK (generation > 0 AND actor_id > 0 AND deadline_at > started_at),
    CONSTRAINT ck_inventory_run_result CHECK (
        (status = 'COMPLETED' AND finished_at IS NOT NULL AND receipt_id IS NOT NULL AND sections_json IS NOT NULL)
        OR (status = 'FAILED' AND finished_at IS NOT NULL AND receipt_id IS NULL AND sections_json IS NULL)
        OR (status IN ('PENDING', 'UNKNOWN') AND finished_at IS NULL AND receipt_id IS NULL AND sections_json IS NULL)
    ),
    INDEX idx_inventory_run_current (agent_id, generation, id),
    INDEX idx_inventory_run_snapshot (agent_id, generation, status, id),
    INDEX idx_inventory_run_sweep (status, deadline_at, id)
) ENGINE=InnoDB;

CREATE TABLE host_inventory_entry (
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    entry_id VARCHAR(80) NOT NULL,
    revision BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    name VARCHAR(160) NOT NULL,
    name_key CHAR(64) NOT NULL,
    version_value VARCHAR(192),
    detail VARCHAR(512),
    created_origin VARCHAR(12) NOT NULL,
    updated_origin VARCHAR(12) NOT NULL,
    actor_id BIGINT NOT NULL,
    confirmed BOOLEAN NOT NULL,
    deleted BOOLEAN NOT NULL,
    observation_source VARCHAR(16),
    observation_task_id VARCHAR(64),
    evidence_session_id VARCHAR(64),
    evidence_task_id VARCHAR(64),
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (agent_id, generation, entry_id),
    CONSTRAINT ck_inventory_entry_revision CHECK (revision > 0 AND generation > 0 AND actor_id > 0),
    INDEX idx_inventory_entry_name (agent_id, generation, kind, name_key)
) ENGINE=InnoDB;

CREATE TABLE host_inventory_entry_audit (
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    entry_id VARCHAR(80) NOT NULL,
    revision BIGINT NOT NULL,
    action VARCHAR(12) NOT NULL,
    actor_id BIGINT NOT NULL,
    origin VARCHAR(12) NOT NULL,
    chat_approved BOOLEAN NOT NULL,
    changed_at DATETIME(6) NOT NULL,
    before_json MEDIUMTEXT,
    after_json MEDIUMTEXT NOT NULL,
    PRIMARY KEY (agent_id, generation, entry_id, revision),
    CONSTRAINT fk_inventory_audit_entry FOREIGN KEY (agent_id, generation, entry_id)
        REFERENCES host_inventory_entry (agent_id, generation, entry_id)
) ENGINE=InnoDB;
