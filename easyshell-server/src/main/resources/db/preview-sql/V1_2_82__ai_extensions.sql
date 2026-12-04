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
    CONSTRAINT fk_ai_mcp_invocation_extension FOREIGN KEY (extension_id) REFERENCES ai_extension(id)
);
CREATE UNIQUE INDEX uk_ai_mcp_invocation_call ON ai_mcp_invocation(session_id,run_id,tool_call_id);
CREATE INDEX idx_ai_mcp_invocation_pending ON ai_mcp_invocation(session_id,state,created_at);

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
