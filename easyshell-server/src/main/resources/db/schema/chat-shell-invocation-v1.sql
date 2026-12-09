CREATE TABLE ai_chat_shell_invocation (
    invocation_id VARCHAR(64) NOT NULL PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    actor_user_id BIGINT NOT NULL,
    origin_run_id VARCHAR(64) NOT NULL,
    assistant_message_id BIGINT NULL,
    tool_name VARCHAR(64) NOT NULL,
    command_preview VARCHAR(256) NOT NULL,
    approval_task_id VARCHAR(64) NULL,
    dispatched_task_id VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_chat_shell_invocation_scope(session_id,actor_user_id,created_at),
    CONSTRAINT uk_chat_shell_invocation_approval UNIQUE(approval_task_id),
    CONSTRAINT uk_chat_shell_invocation_dispatch UNIQUE(dispatched_task_id),
    CONSTRAINT fk_chat_shell_invocation_session FOREIGN KEY(session_id) REFERENCES ai_chat_session(id) ON DELETE CASCADE
) ENGINE=InnoDB;

ALTER TABLE ai_iteration_message ADD COLUMN invocation_id VARCHAR(64) NULL;
ALTER TABLE ai_chat_continuation ADD COLUMN parent_link_required BOOLEAN NOT NULL DEFAULT FALSE;
