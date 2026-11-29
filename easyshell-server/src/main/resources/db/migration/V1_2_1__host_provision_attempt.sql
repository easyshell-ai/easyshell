-- Preserve every legacy credential and diagnostic unchanged; do not invent actors or attempts.
ALTER TABLE host_credential MODIFY COLUMN provision_status VARCHAR(40) NOT NULL;
ALTER TABLE host_credential ADD COLUMN archived_at TIMESTAMP(6) NULL;
ALTER TABLE host_credential ADD COLUMN active_attempt_id VARCHAR(36) NULL;
ALTER TABLE host_credential ADD COLUMN latest_attempt_id VARCHAR(36) NULL;
ALTER TABLE host_credential ADD COLUMN target_revision BIGINT NOT NULL DEFAULT 1;
ALTER TABLE host_credential ADD COLUMN eligible_revision BIGINT NULL;
ALTER TABLE host_credential ADD COLUMN inspected_at TIMESTAMP(6) NULL;
CREATE TABLE host_provision_owner (
 id INTEGER NOT NULL PRIMARY KEY,
 owner_id VARCHAR(36) NOT NULL
) ENGINE=InnoDB;
CREATE TABLE host_provision_attempt (
 id VARCHAR(36) NOT NULL PRIMARY KEY,
 credential_id BIGINT NOT NULL,
 initiated_by BIGINT NOT NULL,
 actor_name VARCHAR(64) NOT NULL,
 operation VARCHAR(20) NOT NULL DEFAULT 'INSTALL',
 target_revision BIGINT NOT NULL DEFAULT 1,
 managed_install_id VARCHAR(36) NULL,
 artifact_sha256 VARCHAR(64) NULL,
 status VARCHAR(40) NOT NULL,
 claim_token VARCHAR(36) NULL,
 owner_id VARCHAR(36) NOT NULL,
 summary VARCHAR(256) NOT NULL,
 stage_log TEXT NOT NULL,
 audit_pending TINYINT NOT NULL DEFAULT 1,
 created_at TIMESTAMP(6) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL,
 deadline_at TIMESTAMP(6) NOT NULL,
 finished_at TIMESTAMP(6) NULL,
 KEY idx_host_attempt_credential(credential_id, created_at)
) ENGINE=InnoDB;
CREATE TABLE host_managed_install (
 id VARCHAR(36) NOT NULL PRIMARY KEY,
 credential_id BIGINT NOT NULL,
 attempt_id VARCHAR(36) NOT NULL,
 install_nonce VARCHAR(64) NOT NULL,
 target_revision BIGINT NOT NULL,
 agent_id VARCHAR(64) NOT NULL,
 arch VARCHAR(10) NOT NULL,
 host_key_sha256 VARCHAR(64) NOT NULL,
 binary_sha256 VARCHAR(64) NOT NULL,
 config_sha256 VARCHAR(64) NOT NULL,
 unit_sha256 VARCHAR(64) NOT NULL,
 unit_path VARCHAR(128) NOT NULL,
 inventory_json TEXT NOT NULL,
 lifecycle VARCHAR(32) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 created_at TIMESTAMP(6) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL
) ENGINE=InnoDB;
CREATE TABLE host_provision_confirmation (
 id VARCHAR(36) NOT NULL PRIMARY KEY,
 actor_id BIGINT NOT NULL,
 credential_id BIGINT NOT NULL,
 install_id VARCHAR(36) NOT NULL,
 install_revision BIGINT NOT NULL,
 target_revision BIGINT NOT NULL,
 operation VARCHAR(20) NOT NULL,
 artifact_sha256 VARCHAR(64) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL,
 consumed_at TIMESTAMP(6) NULL
) ENGINE=InnoDB;
