-- tool_call_id is the internal ai_team_tool_call.id, NOT the provider's replay key.
ALTER TABLE ai_team_tool_call ADD CONSTRAINT uk_tool_internal_parent UNIQUE (parent_call_id,id);
CREATE TABLE ai_team_tool_provision_ref (
    parent_call_id VARCHAR(64) NOT NULL,
    tool_call_id VARCHAR(128) NOT NULL,
    credential_id BIGINT NOT NULL,
    provision_attempt_id VARCHAR(36) NULL,
    provision_confirmation_id VARCHAR(36) NULL,
    operation VARCHAR(16) NOT NULL,
    submitted_by BIGINT NOT NULL,
    confirmation_json TEXT NULL,
    PRIMARY KEY (parent_call_id, tool_call_id),
    CONSTRAINT fk_tool_provision_call FOREIGN KEY (parent_call_id,tool_call_id)
        REFERENCES ai_team_tool_call(parent_call_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_tool_provision_credential FOREIGN KEY (credential_id)
        REFERENCES host_credential(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_tool_provision_attempt FOREIGN KEY (provision_attempt_id)
        REFERENCES host_provision_attempt(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_tool_provision_confirmation FOREIGN KEY (provision_confirmation_id)
        REFERENCES host_provision_confirmation(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_tool_provision_ref CHECK (submitted_by>0 AND (
        (operation='INSTALL' AND provision_attempt_id IS NOT NULL AND provision_confirmation_id IS NULL AND confirmation_json IS NULL)
        OR (operation='UNINSTALL' AND provision_attempt_id IS NULL AND provision_confirmation_id IS NOT NULL AND confirmation_json IS NOT NULL)))
) ENGINE=InnoDB;
