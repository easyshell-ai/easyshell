-- Durable sub-agent terminal notification outbox (OpenCode v2 background-result delivery).
-- One row per child run; WAITING_INPUT and UNKNOWN are never terminal notifications.
-- Repeat delivery or restart replay only completes parent inbox admission and never re-runs the child.
CREATE TABLE ai_chat_subagent_notification (
    notification_id VARCHAR(64) NOT NULL,
    parent_session_id VARCHAR(64) NOT NULL,
    child_session_id VARCHAR(64) NOT NULL,
    child_run_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    source_ip VARCHAR(64) NULL,
    agent_name VARCHAR(64) NOT NULL,
    description VARCHAR(255) NOT NULL,
    terminal_status VARCHAR(24) NOT NULL,
    result_body LONGTEXT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    queue_item_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    delivered_at TIMESTAMP(6) NULL,
    PRIMARY KEY (notification_id),
    CONSTRAINT uk_subagent_notif_child_run UNIQUE (child_run_id),
    CONSTRAINT ck_subagent_notif_status CHECK (terminal_status IN ('COMPLETED','FAILED','CANCELLED')),
    CONSTRAINT ck_subagent_notif_state CHECK (state IN ('PENDING','DELIVERED','DISCARDED'))
);
CREATE INDEX idx_subagent_notif_parent ON ai_chat_subagent_notification (parent_session_id, state, created_at);
CREATE INDEX idx_subagent_notif_state ON ai_chat_subagent_notification (state, created_at);
