CREATE TABLE ai_ops_repair_attempt (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    incident_id BIGINT NOT NULL,
    active_incident_id BIGINT NULL UNIQUE,
    invocation_id VARCHAR(64) NOT NULL UNIQUE,
    plan_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    actor_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    active_agent_id VARCHAR(64) NULL,
    active_generation BIGINT NULL,
    scope_revision VARCHAR(256) NOT NULL,
    state VARCHAR(32) NOT NULL,
    intent_json MEDIUMTEXT NOT NULL,
    before_json MEDIUMTEXT NOT NULL,
    send_before_json MEDIUMTEXT NULL,
    reuse_eligible_at_send BOOLEAN NOT NULL DEFAULT FALSE,
    after_json MEDIUMTEXT NULL,
    pending_task_id VARCHAR(64) NULL UNIQUE,
    dispatched_task_id VARCHAR(64) NULL UNIQUE,
    authorization_id BIGINT NULL,
    asset_id BIGINT NULL,
    job_id VARCHAR(64) NULL,
    receipt_at TIMESTAMP(6) NULL,
    checked_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_ai_ops_repair_active_host UNIQUE (active_agent_id, active_generation)
);
CREATE INDEX idx_ai_ops_repair_incident ON ai_ops_repair_attempt(incident_id, id);
CREATE INDEX idx_ai_ops_repair_state ON ai_ops_repair_attempt(state, checked_at, id);

CREATE TABLE ai_ops_repair_asset (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    digest VARCHAR(64) NOT NULL UNIQUE,
    execution_digest VARCHAR(64) NOT NULL,
    script_id BIGINT NULL,
    library_version INT NULL,
    execution_json MEDIUMTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_ai_ops_repair_asset_execution ON ai_ops_repair_asset(execution_digest, id);

CREATE TABLE ai_ops_repair_authorization (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    originating_attempt_id BIGINT NOT NULL UNIQUE,
    actor_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    state VARCHAR(20) NOT NULL,
    asset_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revoked_at TIMESTAMP(6) NULL,
    revoked_by BIGINT NULL
);
CREATE INDEX idx_ai_ops_repair_auth_host ON ai_ops_repair_authorization(actor_id, agent_id, generation, state);

CREATE TABLE ai_ops_repair_experience (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    origin_attempt_id BIGINT NOT NULL,
    verified_attempt_id BIGINT NULL UNIQUE,
    scope_kind VARCHAR(12) NOT NULL,
    cluster_id BIGINT NULL,
    title VARCHAR(128) NOT NULL,
    summary VARCHAR(1024) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_ai_ops_repair_experience_scope ON ai_ops_repair_experience(scope_kind, cluster_id, id);
