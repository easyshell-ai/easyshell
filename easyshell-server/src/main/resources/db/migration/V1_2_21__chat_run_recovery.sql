-- Read-only recovery facts: no request/input sufficient to dispatch or resume execution.
-- Snapshot, bounded event ring and watermarks are replaced atomically in one transaction.
CREATE TABLE ai_chat_run_snapshot (
    run_order BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    run_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    oldest_sequence BIGINT NOT NULL,
    latest_sequence BIGINT NOT NULL,
    content LONGTEXT NOT NULL,
    content_truncated BOOLEAN NOT NULL,
    events_json LONGTEXT NOT NULL,
    finished BOOLEAN NOT NULL,
    assistant_message_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uk_chat_run_recovery_id UNIQUE (run_id),
    CONSTRAINT ck_chat_run_recovery_watermark CHECK (latest_sequence >= 0 AND oldest_sequence >= 1 AND oldest_sequence <= latest_sequence + 1)
);
CREATE INDEX idx_chat_run_recovery_session ON ai_chat_run_snapshot (session_id, created_at, run_order);
