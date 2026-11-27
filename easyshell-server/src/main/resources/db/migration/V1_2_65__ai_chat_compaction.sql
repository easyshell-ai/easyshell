-- Summary checkpoint for model context only. Full conversation history remains in
-- ai_chat_message and is never deleted or rewritten by compaction.
-- 1.2.64 is the dialect-aware monitor-shell-kind Java migration, so compaction takes 1.2.65.
CREATE TABLE ai_chat_compaction (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(16) NOT NULL,
    summary MEDIUMTEXT NULL,
    keep_from_message_id BIGINT NULL,
    covered_from_message_id BIGINT NULL,
    covered_to_message_id BIGINT NULL,
    provider VARCHAR(64) NULL,
    model VARCHAR(128) NULL,
    native_payload MEDIUMTEXT NULL,
    tokens_before INT NULL,
    tokens_after INT NULL,
    error VARCHAR(1000) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT ck_ai_chat_compaction_status CHECK (status IN ('RUNNING','COMPLETED','FAILED')),
    CONSTRAINT ck_ai_chat_compaction_reason CHECK (reason IN ('AUTO','MANUAL'))
);
CREATE INDEX idx_ai_chat_compaction_session_status ON ai_chat_compaction (session_id, status, id);
CREATE INDEX idx_ai_chat_compaction_session_created ON ai_chat_compaction (session_id, created_at);
