CREATE TABLE IF NOT EXISTS ai_ops_notice (
    id BIGINT NOT NULL AUTO_INCREMENT,
    incident_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    session_id VARCHAR(64),
    notice_type VARCHAR(24) NOT NULL,
    event_key VARCHAR(128) NOT NULL,
    channel VARCHAR(32) NOT NULL,
    title VARCHAR(200) NOT NULL,
    body VARCHAR(500) NOT NULL,
    state VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    claimed_at DATETIME(6),
    PRIMARY KEY (id),
    CONSTRAINT uk_ai_ops_notice_event UNIQUE (incident_id, notice_type, event_key, channel)
);
CREATE INDEX idx_ai_ops_notice_pending ON ai_ops_notice (state, id);

CREATE TABLE IF NOT EXISTS ai_ops_inquiry (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    question VARCHAR(2000) NOT NULL,
    answer TEXT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_ai_ops_inquiry_session ON ai_ops_inquiry (session_id, id);
