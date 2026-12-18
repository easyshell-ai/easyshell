CREATE TABLE ai_chat_session_tool_binding (
    session_id VARCHAR(64) NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL,
    tools_json LONGTEXT NOT NULL,
    CONSTRAINT ck_chat_session_tool_revision CHECK (revision > 0),
    CONSTRAINT fk_chat_session_tool_session FOREIGN KEY (session_id)
        REFERENCES ai_chat_session(id) ON DELETE CASCADE
) ENGINE=InnoDB;
