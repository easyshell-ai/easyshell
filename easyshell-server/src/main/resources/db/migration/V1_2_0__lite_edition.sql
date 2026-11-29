-- Direct upgrade from released v1.1.2. No unpublished ACL or birth-marker tables.
-- Historical audit, run, confirmation and identity records are retained permanently.
CREATE TABLE workflow (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, name VARCHAR(128) NOT NULL, description VARCHAR(512),
 category VARCHAR(50), status VARCHAR(16) NOT NULL, visibility VARCHAR(16) NOT NULL, source VARCHAR(32),
 created_by BIGINT NOT NULL, current_version_id BIGINT, run_count INT NOT NULL DEFAULT 0,
 success_count INT NOT NULL DEFAULT 0, last_run_at DATETIME, created_at DATETIME, updated_at DATETIME,
 KEY idx_wf_category(category), KEY idx_wf_status_visibility(status,visibility), KEY idx_wf_created_by(created_by)
) ENGINE=InnoDB;
CREATE TABLE workflow_version (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, workflow_id BIGINT NOT NULL, version INT NOT NULL,
 base_version INT NOT NULL DEFAULT 0, definition_json MEDIUMTEXT NOT NULL, definition_sha256 CHAR(64) NOT NULL,
 changelog VARCHAR(512), is_valid TINYINT NOT NULL DEFAULT 0, estimated_risk VARCHAR(16),
 published_at DATETIME, published_by BIGINT, created_at DATETIME, updated_at DATETIME,
 UNIQUE KEY uk_wv_workflow_version(workflow_id,version)
) ENGINE=InnoDB;
CREATE TABLE workflow_run (
 id VARCHAR(64) NOT NULL PRIMARY KEY, workflow_id BIGINT NOT NULL, version_id BIGINT NOT NULL,
 version_no INT NOT NULL, trigger_type VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
 input_json MEDIUMTEXT, output_json MEDIUMTEXT, error_message VARCHAR(1024), variables_json MEDIUMTEXT,
 variables_truncated TINYINT NOT NULL DEFAULT 0, current_nodes VARCHAR(512), cancel_requested TINYINT NOT NULL DEFAULT 0,
 owner_instance VARCHAR(128), heartbeat_at DATETIME, idempotency_key VARCHAR(128), risk_snapshot_json MEDIUMTEXT,
 started_by BIGINT, started_at DATETIME, finished_at DATETIME, duration_ms BIGINT, created_at DATETIME, updated_at DATETIME,
 UNIQUE KEY uk_wfr_idem(started_by,idempotency_key), KEY idx_wfr_workflow(workflow_id), KEY idx_wfr_status(status),
 KEY idx_wfr_started_at(started_at), KEY idx_wfr_owner_heartbeat(owner_instance,heartbeat_at)
) ENGINE=InnoDB;
CREATE TABLE workflow_node_run (
 id VARCHAR(64) NOT NULL PRIMARY KEY, run_id VARCHAR(64) NOT NULL, node_key VARCHAR(64) NOT NULL,
 node_type VARCHAR(32) NOT NULL, attempt INT NOT NULL DEFAULT 1, status VARCHAR(16) NOT NULL,
 input_json MEDIUMTEXT, output_json MEDIUMTEXT, output_sha256 CHAR(64), preview_sha256 CHAR(64), raw_params VARCHAR(256),
 artifact_ids VARCHAR(512), error_message VARCHAR(1024), warning_message VARCHAR(1024), agent_versions MEDIUMTEXT,
 cancel_delivered TINYINT NOT NULL DEFAULT 0, task_id VARCHAR(64), approval_id BIGINT, started_at DATETIME,
 finished_at DATETIME, duration_ms BIGINT, created_at DATETIME, updated_at DATETIME,
 UNIQUE KEY uk_node_run(run_id,node_key,attempt), KEY idx_wnr_run(run_id), KEY idx_wnr_status(status), KEY idx_wnr_task(task_id)
) ENGINE=InnoDB;
CREATE TABLE workflow_approval (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, run_id VARCHAR(64) NOT NULL, node_key VARCHAR(64) NOT NULL,
 node_type VARCHAR(32) NOT NULL, title VARCHAR(256) NOT NULL, detail_json MEDIUMTEXT, risk_level VARCHAR(16),
 risk_matches VARCHAR(1024), status VARCHAR(16) NOT NULL, approver_role VARCHAR(32) NOT NULL DEFAULT 'USER',
 decided_by BIGINT, decided_at DATETIME, decision_comment VARCHAR(512), expires_at DATETIME, version INT NOT NULL DEFAULT 0,
 created_at DATETIME, updated_at DATETIME, KEY idx_appr_run(run_id), KEY idx_appr_status(status), KEY idx_appr_expires(expires_at)
) ENGINE=InnoDB;
CREATE TABLE host_identity (
 agent_id VARCHAR(64) NOT NULL PRIMARY KEY, generation BIGINT NOT NULL DEFAULT 0, active TINYINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;
CREATE TABLE workflow_dispatch_approval_binding (
 approval_id BIGINT NOT NULL PRIMARY KEY, dispatch_script_type VARCHAR(16) NOT NULL,
 dispatch_node_run_id VARCHAR(64) NOT NULL, dispatch_attempt INT NOT NULL, dispatch_user_id BIGINT NOT NULL,
 dispatch_script_hmac CHAR(64) NOT NULL, dispatch_intent_hmac CHAR(64) NOT NULL, dispatch_targets MEDIUMTEXT NOT NULL,
 dispatch_timeout_sec INT NOT NULL, dispatch_consumed_at DATETIME, dispatch_task_id VARCHAR(64)
) ENGINE=InnoDB;
CREATE TABLE task_target_snapshot (
 task_id VARCHAR(64) NOT NULL PRIMARY KEY, target_count INT NOT NULL, completed TINYINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;
CREATE TABLE task_target_snapshot_item (
 task_id VARCHAR(64) NOT NULL, agent_id VARCHAR(64) NOT NULL, generation BIGINT NOT NULL,
 PRIMARY KEY(task_id,agent_id), CONSTRAINT fk_task_target_snapshot_item FOREIGN KEY(task_id) REFERENCES task_target_snapshot(task_id)
) ENGINE=InnoDB;
CREATE TABLE workflow_run_provenance (
 run_id VARCHAR(64) NOT NULL PRIMARY KEY, version_id BIGINT NOT NULL, definition_sha256 CHAR(64) NOT NULL,
 source_kind VARCHAR(16) NOT NULL, task_count INT NOT NULL, completed TINYINT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE workflow_run_provenance_task (
 run_id VARCHAR(64) NOT NULL, task_id VARCHAR(64) NOT NULL, PRIMARY KEY(run_id,task_id), UNIQUE(task_id),
 CONSTRAINT fk_workflow_provenance_task FOREIGN KEY(run_id) REFERENCES workflow_run_provenance(run_id)
) ENGINE=InnoDB;
CREATE TABLE ai_inspect_report_task_binding (
 report_id BIGINT NOT NULL PRIMARY KEY, task_id VARCHAR(64) NOT NULL UNIQUE,
 CONSTRAINT fk_inspect_binding_snapshot FOREIGN KEY(task_id) REFERENCES task_target_snapshot(task_id)
) ENGINE=InnoDB;
CREATE TABLE agent_enrollment_token (
 token_hash CHAR(64) NOT NULL PRIMARY KEY, agent_id VARCHAR(64) NOT NULL, generation BIGINT NOT NULL,
 initiated_by BIGINT NOT NULL, expires_at TIMESTAMP(6) NOT NULL, consumed_at TIMESTAMP(6) NULL,
 KEY idx_agent_enrollment_active(agent_id,consumed_at)
) ENGINE=InnoDB;
CREATE TABLE agent_bound_key (
 agent_id VARCHAR(64) NOT NULL, generation BIGINT NOT NULL, public_key VARCHAR(128) NOT NULL, PRIMARY KEY(agent_id,generation)
) ENGINE=InnoDB;
CREATE TABLE agent_key_challenge (
 challenge_hash CHAR(64) NOT NULL PRIMARY KEY, agent_id VARCHAR(64) NOT NULL, generation BIGINT NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL, consumed_at TIMESTAMP(6) NULL,
 KEY idx_agent_key_challenge_active(agent_id,consumed_at,expires_at)
) ENGINE=InnoDB;
CREATE TABLE user_refresh_generation (
 user_id BIGINT NOT NULL PRIMARY KEY, generation BIGINT NOT NULL,
 CONSTRAINT chk_user_refresh_generation_nonnegative CHECK(generation>=0)
) ENGINE=InnoDB;
CREATE TABLE workflow_recovery_run (
 run_id VARCHAR(64) NOT NULL PRIMARY KEY, last_round BIGINT NOT NULL DEFAULT 0, active_round BIGINT NULL
) ENGINE=InnoDB;
CREATE TABLE workflow_recovery_batch (
 run_id VARCHAR(64) NOT NULL, claim_round BIGINT NOT NULL, owner_id VARCHAR(128) NOT NULL, fencing_token VARCHAR(36) NOT NULL,
 expires_at TIMESTAMP(6) NOT NULL, created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), closed_at TIMESTAMP(6) NULL,
 PRIMARY KEY(run_id,claim_round), UNIQUE(fencing_token)
) ENGINE=InnoDB;
CREATE TABLE workflow_recovery_member (
 run_id VARCHAR(64) NOT NULL, claim_round BIGINT NOT NULL, node_run_id VARCHAR(64) NOT NULL,
 node_key VARCHAR(64) NOT NULL, attempt INT NOT NULL, claim_state VARCHAR(16) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), PRIMARY KEY(run_id,claim_round,node_run_id,attempt),
 UNIQUE(node_run_id,attempt), CONSTRAINT chk_recovery_state CHECK(claim_state IN
 ('CLAIMED','ENTERED','UNCERTAIN','SUCCEEDED','FAILED','CANCELLED')), CONSTRAINT chk_recovery_attempt CHECK(attempt>0)
) ENGINE=InnoDB;
CREATE TABLE dispatch_confirmation (
 id VARCHAR(64) NOT NULL PRIMARY KEY, pending_task_id VARCHAR(64) NOT NULL, submitted_by BIGINT NOT NULL,
 submitted_username VARCHAR(64) NOT NULL, source VARCHAR(32) NOT NULL, script_type VARCHAR(32) NOT NULL,
 final_script MEDIUMTEXT NOT NULL, targets_json MEDIUMTEXT NOT NULL, script_preview MEDIUMTEXT NOT NULL,
 timeout_seconds INT NOT NULL, intent_hmac CHAR(64) NOT NULL, risk_level VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL,
 created_at DATETIME(6) NOT NULL, expires_at DATETIME(6) NOT NULL, decided_by BIGINT, decided_at DATETIME(6),
 consumed_at DATETIME(6), dispatched_task_id VARCHAR(64), version INT NOT NULL DEFAULT 0,
 UNIQUE KEY uk_dispatch_confirmation_pending(pending_task_id), UNIQUE KEY uk_dispatch_confirmation_task(dispatched_task_id),
 KEY idx_dispatch_confirmation_expiry(status,expires_at)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS lite_setup_state (id INT NOT NULL PRIMARY KEY, initialized TINYINT NOT NULL) ENGINE=InnoDB;
INSERT INTO lite_setup_state(id,initialized)
SELECT 1,1 WHERE NOT EXISTS(SELECT 1 FROM lite_setup_state WHERE id=1);
UPDATE lite_setup_state SET initialized=1 WHERE EXISTS(SELECT 1 FROM sys_user)
 OR EXISTS(SELECT 1 FROM audit_log) OR EXISTS(SELECT 1 FROM agent) OR EXISTS(SELECT 1 FROM task);
INSERT INTO user_refresh_generation(user_id,generation) SELECT id,0 FROM sys_user;
INSERT INTO host_identity(agent_id,generation,active) SELECT id,1,1 FROM agent;
ALTER TABLE ai_scheduled_task ADD COLUMN execution_user_id BIGINT NULL;
UPDATE ai_scheduled_task SET execution_user_id=created_by;
ALTER TABLE ai_inspect_report ADD COLUMN pending_task_id VARCHAR(64) NULL;
ALTER TABLE ai_inspect_report ADD COLUMN execution_task_id VARCHAR(64) NULL;
ALTER TABLE ai_inspect_report ADD COLUMN postprocess_state VARCHAR(32) NULL;
ALTER TABLE ai_inspect_report ADD COLUMN postprocess_config_json TEXT NULL;
