-- One authoritative lifecycle row per user-visible conversation turn.
CREATE TABLE ai_chat_turn (
    id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    user_id BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    active_run_id VARCHAR(64) NULL,
    approval_task_id VARCHAR(64) NULL,
    question_id VARCHAR(64) NULL,
    authorization_digest CHAR(64) NULL,
    runtime_digest CHAR(64) NULL,
    last_error VARCHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at TIMESTAMP(6) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT ck_chat_turn_status CHECK (status IN ('RUNNING','WAITING_APPROVAL','WAITING_QUESTION','RESUMING','COMPLETED','FAILED','CANCELLED','UNKNOWN')),
    CONSTRAINT ck_chat_turn_version CHECK (version >= 0)
);
CREATE INDEX idx_chat_turn_session ON ai_chat_turn(session_id, created_at);
CREATE INDEX idx_chat_turn_active_run ON ai_chat_turn(active_run_id);
CREATE INDEX idx_chat_turn_user_status ON ai_chat_turn(user_id, status, updated_at);

-- Every run is an attempt inside the turn; a suspended run is an attempt that may be superseded.
CREATE TABLE ai_chat_run_attempt (
    run_id VARCHAR(64) NOT NULL,
    turn_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    attempt_no INT NOT NULL,
    status VARCHAR(32) NOT NULL,
    assistant_message_id BIGINT NULL,
    last_error VARCHAR(64) NULL,
    started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at TIMESTAMP(6) NULL,
    PRIMARY KEY (run_id),
    CONSTRAINT uk_chat_run_attempt_no UNIQUE (turn_id, attempt_no),
    CONSTRAINT ck_chat_run_attempt_status CHECK (status IN ('RUNNING','SUSPENDED','RESUMING','COMPLETED','FAILED','CANCELLED','UNKNOWN'))
);
CREATE INDEX idx_chat_run_attempt_turn ON ai_chat_run_attempt(turn_id, attempt_no);
CREATE INDEX idx_chat_run_attempt_session ON ai_chat_run_attempt(session_id, started_at);
