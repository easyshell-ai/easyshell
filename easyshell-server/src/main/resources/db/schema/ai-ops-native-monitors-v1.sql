CREATE TABLE IF NOT EXISTS ai_ops_native_monitor (
    probe_id BIGINT NOT NULL PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    endpoint VARCHAR(512) NOT NULL,
    definition_json TEXT NOT NULL,
    desired_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    locked BOOLEAN NOT NULL DEFAULT FALSE,
    retired BOOLEAN NOT NULL DEFAULT FALSE,
    trial_after_run_id BIGINT,
    INDEX idx_ai_ops_native_monitor_plan (plan_id, probe_id)
);

CREATE TABLE IF NOT EXISTS ai_ops_native_monitor_change (
    probe_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    plan_version BIGINT NOT NULL,
    action VARCHAR(16) NOT NULL,
    actor_id BIGINT NOT NULL,
    source_session_id VARCHAR(64),
    reason VARCHAR(1024),
    definition_json TEXT NOT NULL,
    trial_json MEDIUMTEXT,
    changed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (probe_id, version)
);

CREATE TABLE IF NOT EXISTS ai_ops_network_reuse (
    plan_id BIGINT NOT NULL,
    probe_id BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    endpoint VARCHAR(512) NOT NULL,
    source_session_id VARCHAR(64) NOT NULL,
    attached_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (plan_id, probe_id)
);
