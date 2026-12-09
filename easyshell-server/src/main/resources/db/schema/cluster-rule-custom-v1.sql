CREATE TABLE cluster_rule_template (
    id VARCHAR(36) PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    rule_json MEDIUMTEXT NOT NULL,
    UNIQUE (actor_id, name)
);

CREATE TABLE cluster_rule_shell_run (
    id VARCHAR(36) PRIMARY KEY,
    batch_id BIGINT,
    actor_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    script_hash VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    test_json MEDIUMTEXT,
    started_at DATETIME(6) NOT NULL,
    deadline_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_rule_shell_batch FOREIGN KEY (batch_id) REFERENCES cluster_rule_batch(id) ON DELETE CASCADE,
    UNIQUE (batch_id, agent_id, script_hash)
);

CREATE INDEX idx_rule_shell_test ON cluster_rule_shell_run (actor_id, agent_id, generation, script_hash, started_at);
