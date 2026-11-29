-- Actual provider observations only. No estimates, prices, budgets or message content.
CREATE TABLE ai_chat_actual_usage (
    invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    agent_identity_id VARCHAR(64) NULL,
    provider VARCHAR(256) NULL,
    model VARCHAR(256) NULL,
    started_at DATETIME(6) NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    input_tokens BIGINT NULL,
    output_tokens BIGINT NULL,
    CONSTRAINT ck_chat_actual_usage_outcome CHECK (outcome IN ('RUNNING','REPORTED','UNKNOWN','NOT_SENT')),
    CONSTRAINT ck_chat_actual_usage_tokens CHECK (
        (outcome='REPORTED' AND input_tokens IS NOT NULL AND output_tokens IS NOT NULL
            AND input_tokens>=0 AND output_tokens>=0
            AND input_tokens<=9223372036854775807-output_tokens)
        OR (outcome<>'REPORTED' AND input_tokens IS NULL AND output_tokens IS NULL))
);
CREATE INDEX idx_chat_actual_usage_time ON ai_chat_actual_usage(started_at,invocation_id);
CREATE INDEX idx_chat_actual_usage_session ON ai_chat_actual_usage(session_id,started_at);
CREATE INDEX idx_chat_actual_usage_agent ON ai_chat_actual_usage(agent_identity_id,started_at);
