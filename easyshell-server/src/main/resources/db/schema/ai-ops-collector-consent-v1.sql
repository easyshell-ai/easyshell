CREATE TABLE IF NOT EXISTS ai_ops_collector_consent (
    rule_id BIGINT NOT NULL PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    plan_version BIGINT NOT NULL,
    pending_task_id VARCHAR(64) NOT NULL UNIQUE,
    rule_fingerprint VARCHAR(64) NOT NULL,
    probes_json TEXT NOT NULL,
    completed BOOLEAN NOT NULL DEFAULT FALSE,
    last_checked_at TIMESTAMP(6),
    INDEX idx_ai_ops_collector_consent_pending (completed, last_checked_at, rule_id)
);
