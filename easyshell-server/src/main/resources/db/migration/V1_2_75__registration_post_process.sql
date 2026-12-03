CREATE TABLE host_registration_post_process (
 id VARCHAR(36) NOT NULL PRIMARY KEY,
 agent_id VARCHAR(64) NOT NULL,
 installation_proof VARCHAR(64) NOT NULL,
 state VARCHAR(24) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 last_error VARCHAR(128) NULL,
 created_at TIMESTAMP(6) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL
);
CREATE UNIQUE INDEX uk_host_registration_post_process ON host_registration_post_process(agent_id, installation_proof);
CREATE INDEX idx_host_registration_post_process_state ON host_registration_post_process(state, updated_at);
