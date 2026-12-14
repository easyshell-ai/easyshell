CREATE TABLE IF NOT EXISTS ai_ops_plan (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    definition_json TEXT NOT NULL,
    enabled BOOLEAN NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    reconciliation_error VARCHAR(128),
    reconciled_at TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

CREATE TABLE IF NOT EXISTS ai_ops_network_probe (
    plan_id BIGINT NOT NULL,
    probe_id BIGINT NOT NULL,
    link_version BIGINT NOT NULL,
    linked BOOLEAN NOT NULL,
    agent_id VARCHAR(64),
    generation BIGINT,
    PRIMARY KEY (plan_id, probe_id),
    INDEX idx_ai_ops_network_probe (probe_id, linked)
);

CREATE TABLE IF NOT EXISTS ai_ops_rule (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    probe_revision BIGINT NOT NULL,
    definition_json TEXT NOT NULL,
    enabled BOOLEAN NOT NULL,
    locked BOOLEAN NOT NULL DEFAULT FALSE,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    INDEX idx_ai_ops_rule_plan (plan_id, id)
);

CREATE TABLE IF NOT EXISTS ai_ops_rule_change (
    rule_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    actor_id BIGINT NOT NULL,
    source_session_id VARCHAR(64),
    reason VARCHAR(1024),
    definition_json TEXT NOT NULL,
    changed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (rule_id, version)
);

CREATE TABLE IF NOT EXISTS ai_ops_rule_instance (
    rule_id BIGINT NOT NULL,
    plan_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    probe_id BIGINT NOT NULL,
    rule_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    PRIMARY KEY (rule_id, agent_id),
    UNIQUE KEY uq_ai_ops_instance_probe (probe_id),
    INDEX idx_ai_ops_instance_plan (plan_id, rule_id)
);

CREATE TABLE IF NOT EXISTS ai_ops_signal_state (
    plan_id BIGINT NOT NULL,
    probe_id BIGINT NOT NULL,
    plan_version BIGINT NOT NULL,
    binding_version BIGINT NOT NULL DEFAULT 0,
    probe_version BIGINT,
    last_run_id BIGINT,
    last_observed_at TIMESTAMP(6),
    latest_json MEDIUMTEXT,
    incident_id BIGINT,
    PRIMARY KEY (plan_id, probe_id),
    INDEX idx_ai_ops_signal_probe (probe_id, plan_id)
);

CREATE TABLE IF NOT EXISTS ai_ops_incident (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    rule_id BIGINT,
    probe_id BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    target MEDIUMTEXT NOT NULL,
    agent_id VARCHAR(64),
    generation BIGINT,
    observation_agent_id VARCHAR(64),
    observation_generation BIGINT,
    status VARCHAR(16) NOT NULL,
    session_id VARCHAR(64) NOT NULL UNIQUE,
    previous_session_id VARCHAR(64),
    trigger_json MEDIUMTEXT NOT NULL,
    latest_json MEDIUMTEXT NOT NULL,
    recovery_json MEDIUMTEXT,
    trend_json TEXT NOT NULL,
    started_at TIMESTAMP(6) NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    recovered_at TIMESTAMP(6),
    INDEX idx_ai_ops_incident_plan (plan_id, id),
    INDEX idx_ai_ops_incident_host (agent_id, id),
    INDEX idx_ai_ops_incident_probe (plan_id, probe_id, id)
);

CREATE TABLE IF NOT EXISTS ai_ops_start (
    session_id VARCHAR(64) NOT NULL PRIMARY KEY,
    start_order BIGINT NOT NULL AUTO_INCREMENT UNIQUE,
    plan_id BIGINT NOT NULL,
    plan_version BIGINT NOT NULL,
    incident_id BIGINT,
    actor_id BIGINT NOT NULL,
    run_id VARCHAR(64),
    status VARCHAR(16) NOT NULL,
    error VARCHAR(128),
    claim_token VARCHAR(64),
    lease_until TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uq_ai_ops_start_incident (incident_id),
    UNIQUE KEY uq_ai_ops_start_run (run_id),
    INDEX idx_ai_ops_start_status (status, lease_until, created_at),
    INDEX idx_ai_ops_start_plan (plan_id, incident_id, start_order)
);
