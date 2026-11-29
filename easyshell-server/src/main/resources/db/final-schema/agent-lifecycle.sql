-- Agent lifecycle: one-time bootstrap/allocation sessions and per-host config overrides.
-- tokens are stored as SHA-256 digests only; bound enrollment secrets are AES-GCM encrypted.
CREATE TABLE agent_bootstrap_session (
    id VARCHAR(36) NOT NULL,
    token_hash CHAR(64) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    mode VARCHAR(16) NOT NULL,
    operation VARCHAR(24) NOT NULL,
    from_mode VARCHAR(16) NULL,
    generation BIGINT NULL,
    server_url VARCHAR(512) NOT NULL,
    hostname VARCHAR(128) NULL,
    status VARCHAR(24) NOT NULL,
    initiated_by BIGINT NOT NULL,
    secret_encrypted TEXT NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    consumed_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL,
    completed_at TIMESTAMP(6) NULL,
    error VARCHAR(512) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_agent_bootstrap_token_hash UNIQUE (token_hash)
);
CREATE INDEX idx_agent_bootstrap_agent_status ON agent_bootstrap_session(agent_id, status, expires_at);
CREATE INDEX idx_agent_bootstrap_status_expiry ON agent_bootstrap_session(status, expires_at);

CREATE TABLE agent_config_override (
    agent_id VARCHAR(64) NOT NULL,
    config_json TEXT NOT NULL,
    updated_by BIGINT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (agent_id)
);

ALTER TABLE host_credential ADD COLUMN bootstrap_session_id VARCHAR(36) NULL;
