-- Reservations survive process loss; UNKNOWN never permits redispatch. Only digests are stored.
CREATE TABLE ai_chat_submission (
    user_id BIGINT NOT NULL,
    key_digest VARCHAR(64) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    run_id VARCHAR(64) NULL,
    session_id VARCHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT pk_chat_submission PRIMARY KEY (user_id, key_digest),
    CONSTRAINT ck_chat_submission_state CHECK (
        (state = 'UNKNOWN' AND run_id IS NULL AND session_id IS NULL)
        OR (state = 'ASSOCIATED' AND run_id IS NOT NULL AND session_id IS NOT NULL)
    )
);
