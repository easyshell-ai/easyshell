ALTER TABLE host_provision_attempt ADD COLUMN bootstrap_session_id VARCHAR(36) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN takeover_old_agent_id VARCHAR(64) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN takeover_backup_cleaned_at TIMESTAMP(6) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_state VARCHAR(24) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_error VARCHAR(128) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_started_at TIMESTAMP(6) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN reconnect_generation BIGINT NULL;

ALTER TABLE agent ADD COLUMN lifecycle_state VARCHAR(32) NULL;
ALTER TABLE agent ADD COLUMN last_heartbeat_epoch_ms BIGINT NULL;
ALTER TABLE agent ADD COLUMN registered_epoch_ms BIGINT NULL;
CREATE INDEX idx_agent_status_heartbeat_epoch ON agent(status, last_heartbeat_epoch_ms);
ALTER TABLE host_managed_install ADD COLUMN registration_verified_at TIMESTAMP(6) NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_proof_sha256 VARCHAR(64) NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN installer_verified_at TIMESTAMP(6) NULL;
ALTER TABLE agent_bootstrap_session ADD COLUMN reconnect_verified_at TIMESTAMP(6) NULL;
ALTER TABLE host_credential ADD COLUMN lifecycle_session_id VARCHAR(36) NULL;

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

ALTER TABLE host_security_scan ADD COLUMN ai_summary MEDIUMTEXT NULL;
CREATE TABLE host_security_edit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    scan_id BIGINT NOT NULL,
    finding_id BIGINT NULL,
    actor_user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    tool_call_id VARCHAR(128) NULL,
    edit_kind VARCHAR(24) NOT NULL,
    previous_version BIGINT NULL,
    current_version BIGINT NULL,
    reason VARCHAR(1000) NOT NULL,
    before_json MEDIUMTEXT NULL,
    after_json MEDIUMTEXT NOT NULL,
    created_epoch_ms BIGINT NOT NULL
);
CREATE INDEX idx_hs_edit_scan ON host_security_edit(scan_id, id);
CREATE INDEX idx_hs_edit_finding ON host_security_edit(finding_id, id);

CREATE TABLE host_security_dispatch_evidence (
    invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,
    scan_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    pending_confirmation BOOLEAN NOT NULL,
    CONSTRAINT uk_hs_dispatch_task UNIQUE (task_id),
    CONSTRAINT fk_hs_dispatch_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan(id),
    CONSTRAINT fk_hs_dispatch_invocation FOREIGN KEY (invocation_id) REFERENCES ai_resource_tool_call(invocation_id)
);
CREATE INDEX idx_hs_dispatch_scan ON host_security_dispatch_evidence(scan_id, run_id);

ALTER TABLE ai_chat_question ADD COLUMN requested_by BIGINT NULL;
CREATE TABLE ai_extension (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    kind VARCHAR(16) NOT NULL,
    name VARCHAR(128) NOT NULL,
    source_url VARCHAR(2048) NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    approval_mode VARCHAR(16) NOT NULL DEFAULT 'EACH_CALL',
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    revision BIGINT NOT NULL DEFAULT 1,
    CONSTRAINT chk_ai_extension_kind CHECK (kind IN ('SKILL','MCP')),
    CONSTRAINT chk_ai_extension_approval CHECK (approval_mode IN ('EACH_CALL','AUTO'))
);
CREATE INDEX idx_ai_extension_kind ON ai_extension(kind, enabled);

CREATE TABLE ai_extension_revision (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    extension_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    version_label VARCHAR(128) NULL,
    content_digest VARCHAR(64) NOT NULL,
    definition_json MEDIUMTEXT NOT NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_ai_extension_revision (extension_id, revision),
    CONSTRAINT fk_ai_extension_revision FOREIGN KEY (extension_id) REFERENCES ai_extension(id) ON DELETE CASCADE
);

-- Account grants are still used by document Skills; MCP connections are shared.
CREATE TABLE ai_extension_grant (
    extension_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (extension_id, user_id),
    CONSTRAINT fk_ai_extension_grant FOREIGN KEY (extension_id) REFERENCES ai_extension(id) ON DELETE CASCADE
);

CREATE TABLE ai_mcp_tool_grant (
    extension_id VARCHAR(64) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    definition_digest VARCHAR(64) NOT NULL,
    description TEXT NOT NULL,
    input_schema MEDIUMTEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (extension_id, tool_name),
    CONSTRAINT fk_ai_mcp_tool_grant FOREIGN KEY (extension_id) REFERENCES ai_extension(id) ON DELETE CASCADE
);

CREATE TABLE ai_extension_credential (
    extension_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    ciphertext MEDIUMTEXT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (extension_id, user_id),
    CONSTRAINT fk_ai_extension_credential FOREIGN KEY (extension_id) REFERENCES ai_extension(id) ON DELETE CASCADE
);

CREATE TABLE ai_mcp_invocation (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    extension_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    tool_digest VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    tool_call_id VARCHAR(128) NOT NULL,
    arguments_json MEDIUMTEXT NOT NULL,
    arguments_digest VARCHAR(64) NOT NULL,
    arguments_preview MEDIUMTEXT NOT NULL,
    state VARCHAR(24) NOT NULL,
    approval_mode VARCHAR(16) NOT NULL,
    resolved_by BIGINT NULL,
    result_summary MEDIUMTEXT NULL,
    error_code VARCHAR(64) NULL,
    expires_at TIMESTAMP(6) NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    resolved_at TIMESTAMP(6) NULL,
    endpoint VARCHAR(2048) NULL,
    CONSTRAINT fk_ai_mcp_invocation_extension FOREIGN KEY (extension_id) REFERENCES ai_extension(id)
);
CREATE UNIQUE INDEX uk_ai_mcp_invocation_call ON ai_mcp_invocation(session_id,run_id,tool_call_id);
CREATE INDEX idx_ai_mcp_invocation_pending ON ai_mcp_invocation(session_id,state,created_at);
