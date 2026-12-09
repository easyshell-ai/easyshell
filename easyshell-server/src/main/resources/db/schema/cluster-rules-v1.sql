CREATE INDEX idx_cluster_agent_agent_cluster ON cluster_agent (agent_id, cluster_id);

CREATE TABLE cluster_rule_version (
    cluster_id BIGINT NOT NULL,
    rule_version BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    description VARCHAR(512),
    rule_json MEDIUMTEXT NOT NULL,
    schedule_json TEXT NOT NULL,
    auto_add_field_values_json MEDIUMTEXT NOT NULL,
    created_by BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (cluster_id, rule_version),
    CONSTRAINT ck_rule_version_ids CHECK (rule_version > 0 AND created_by > 0)
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_current (
    cluster_id BIGINT NOT NULL PRIMARY KEY,
    rule_version BIGINT NOT NULL,
    executor_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(64),
    pause_epoch BIGINT NOT NULL,
    next_refresh_at DATETIME(6),
    CONSTRAINT fk_rule_current_cluster FOREIGN KEY (cluster_id) REFERENCES cluster (id) ON DELETE CASCADE,
    CONSTRAINT fk_rule_current_version FOREIGN KEY (cluster_id, rule_version)
        REFERENCES cluster_rule_version (cluster_id, rule_version),
    CONSTRAINT ck_rule_current_state CHECK (
        executor_id > 0 AND pause_epoch > 0 AND status IN ('ENABLED', 'PAUSED', 'NEEDS_ATTENTION')
    ),
    INDEX idx_rule_current_due (status, next_refresh_at, cluster_id)
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_batch (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    cluster_id BIGINT NOT NULL,
    rule_version BIGINT NOT NULL,
    pause_epoch BIGINT NOT NULL,
    executor_id BIGINT NOT NULL,
    trigger_type VARCHAR(12) NOT NULL,
    status VARCHAR(12) NOT NULL,
    reason VARCHAR(64),
    queued_at DATETIME(6) NOT NULL,
    scheduled_for DATETIME(6),
    retry_of_batch_id BIGINT,
    requested_by BIGINT,
    lease_token VARCHAR(64),
    lease_until DATETIME(6),
    deadline_at DATETIME(6),
    finished_at DATETIME(6),
    membership_revision BIGINT,
    count_add INT,
    count_remove INT,
    count_retain INT,
    count_unknown INT,
    CONSTRAINT fk_rule_batch_version FOREIGN KEY (cluster_id, rule_version)
        REFERENCES cluster_rule_version (cluster_id, rule_version),
    CONSTRAINT ck_rule_batch_trigger CHECK (trigger_type IN ('PUBLISH', 'SCHEDULE', 'MANUAL', 'RETRY')),
    CONSTRAINT ck_rule_batch_schedule CHECK (
        (trigger_type = 'SCHEDULE' AND scheduled_for IS NOT NULL)
        OR (trigger_type <> 'SCHEDULE' AND scheduled_for IS NULL)
    ),
    CONSTRAINT ck_rule_batch_state CHECK (
        status IN ('QUEUED', 'SYNCING', 'APPLYING', 'APPLIED', 'FAILED', 'SUPERSEDED', 'CANCELLED')
    ),
    CONSTRAINT uq_rule_batch_slot UNIQUE (cluster_id, scheduled_for),
    INDEX idx_rule_batch_cluster (cluster_id, id),
    INDEX idx_rule_batch_work (status, lease_until, id)
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_batch_target (
    batch_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    hostname VARCHAR(128),
    run_id BIGINT,
    deferred_at DATETIME(6),
    member_before BOOLEAN NOT NULL DEFAULT FALSE,
    pinned BOOLEAN NOT NULL DEFAULT FALSE,
    decision VARCHAR(12),
    impact VARCHAR(12),
    reason VARCHAR(64),
    source VARCHAR(32),
    observed_at DATETIME(6),
    evidence_json MEDIUMTEXT,
    PRIMARY KEY (batch_id, agent_id),
    CONSTRAINT fk_rule_target_batch FOREIGN KEY (batch_id) REFERENCES cluster_rule_batch (id) ON DELETE CASCADE,
    CONSTRAINT fk_rule_target_run FOREIGN KEY (run_id, agent_id, generation)
        REFERENCES host_facts_run (id, agent_id, generation),
    CONSTRAINT ck_rule_target_generation CHECK (generation > 0),
    INDEX idx_rule_target_identity_run (agent_id, generation, run_id)
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_pin (
    cluster_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    pinned_by BIGINT NOT NULL,
    pinned_at DATETIME(6) NOT NULL,
    PRIMARY KEY (cluster_id, agent_id),
    CONSTRAINT fk_rule_pin_member FOREIGN KEY (cluster_id, agent_id)
        REFERENCES cluster_agent (cluster_id, agent_id) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_preview (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    cluster_id BIGINT,
    actor_id BIGINT NOT NULL,
    draft_json MEDIUMTEXT NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    scope_fingerprint VARCHAR(64) NOT NULL,
    membership_revision BIGINT NOT NULL,
    evaluated_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    next_refresh_at DATETIME(6) NOT NULL,
    references_json MEDIUMTEXT NOT NULL,
    count_add INT NOT NULL,
    count_remove INT NOT NULL,
    count_retain INT NOT NULL,
    count_unknown INT NOT NULL,
    result_cluster_id BIGINT,
    result_rule_version BIGINT,
    result_batch_id BIGINT,
    CONSTRAINT ck_rule_preview_result CHECK (
        (result_cluster_id IS NULL AND result_rule_version IS NULL AND result_batch_id IS NULL)
        OR (result_cluster_id IS NOT NULL AND result_rule_version IS NOT NULL AND result_batch_id IS NOT NULL)
    ),
    INDEX idx_rule_preview_expiry (expires_at, result_batch_id)
) ENGINE=InnoDB;

CREATE TABLE cluster_rule_preview_host (
    preview_id VARCHAR(36) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    hostname VARCHAR(128),
    member_before BOOLEAN NOT NULL,
    pinned BOOLEAN NOT NULL,
    decision VARCHAR(12) NOT NULL,
    impact VARCHAR(12) NOT NULL,
    reason VARCHAR(64) NOT NULL,
    source VARCHAR(32),
    observed_at DATETIME(6),
    PRIMARY KEY (preview_id, agent_id),
    CONSTRAINT fk_rule_preview_host FOREIGN KEY (preview_id)
        REFERENCES cluster_rule_preview (id) ON DELETE CASCADE,
    INDEX idx_rule_preview_impact (preview_id, impact, agent_id)
) ENGINE=InnoDB;
