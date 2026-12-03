ALTER TABLE host_provision_attempt ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN reconnect_generation BIGINT NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN installer_verified_at TIMESTAMP(6) NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL;
ALTER TABLE host_credential ADD COLUMN lifecycle_session_id VARCHAR(36) NULL;
