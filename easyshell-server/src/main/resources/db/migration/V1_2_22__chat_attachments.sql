-- Attachment metadata and filtered text only. Original bytes live in controlled server storage.
CREATE TABLE ai_chat_attachment (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    original_name VARCHAR(255) NOT NULL,
    media_type VARCHAR(100) NOT NULL,
    size_bytes BIGINT NOT NULL,
    uploader_user_id BIGINT NOT NULL,
    session_id VARCHAR(64) NULL,
    message_id BIGINT NULL,
    extracted_text MEDIUMTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT ck_chat_attachment_size CHECK (size_bytes > 0),
    CONSTRAINT ck_chat_attachment_binding CHECK (message_id IS NULL OR session_id IS NOT NULL)
);
CREATE INDEX idx_chat_attachment_session ON ai_chat_attachment (session_id, created_at);
CREATE INDEX idx_chat_attachment_message ON ai_chat_attachment (message_id, created_at);
