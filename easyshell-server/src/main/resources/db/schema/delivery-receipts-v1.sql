ALTER TABLE ai_chat_input ADD COLUMN delivered_digest CHAR(64) NULL;
ALTER TABLE ai_chat_human_turn ADD COLUMN resource_agent_id VARCHAR(128) NULL;
ALTER TABLE ai_chat_human_turn ADD COLUMN workspace_cluster_id BIGINT NULL;
ALTER TABLE ai_chat_business_draft ADD COLUMN chat_provider VARCHAR(128) NULL;
ALTER TABLE ai_chat_business_draft ADD COLUMN chat_model VARCHAR(256) NULL;
ALTER TABLE ai_chat_business_draft ADD COLUMN cancelled_at DATETIME(6) NULL;
ALTER TABLE ai_ops_plan_submission ADD COLUMN receipt_digest CHAR(64) NULL;
ALTER TABLE ai_chat_session ADD COLUMN title_pending BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE ai_chat_draft_receipt (
    draft_id VARCHAR(36) NOT NULL PRIMARY KEY,
    actor_id BIGINT NOT NULL,
    session_id VARCHAR(64) NOT NULL,
    turn_id VARCHAR(64) NOT NULL,
    producer_run_id VARCHAR(64) NOT NULL,
    assistant_message_id BIGINT NOT NULL,
    step_key VARCHAR(24) NOT NULL,
    draft_version BIGINT NOT NULL,
    business_id BIGINT NULL,
    business_digest CHAR(64) NOT NULL,
    receipt_json MEDIUMTEXT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    watch_at DATETIME(6) NULL,
    run_id VARCHAR(64) NULL,
    CONSTRAINT uk_draft_receipt_run UNIQUE (run_id),
    CONSTRAINT fk_draft_receipt_draft FOREIGN KEY (draft_id)
        REFERENCES ai_chat_business_draft(draft_id) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE INDEX idx_draft_receipt_due ON ai_chat_draft_receipt(state, next_attempt_at, draft_id);
CREATE INDEX idx_draft_receipt_session ON ai_chat_draft_receipt(session_id, state, created_at, draft_id);
CREATE INDEX idx_draft_receipt_watch ON ai_chat_draft_receipt(watch_at, draft_id);

CREATE TABLE ai_chat_draft_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    draft_id VARCHAR(36) NOT NULL,
    event_key CHAR(64) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    run_id VARCHAR(64) NULL,
    CONSTRAINT uk_draft_event_run UNIQUE (run_id),
    CONSTRAINT uk_draft_event_key UNIQUE (draft_id, event_key),
    CONSTRAINT fk_draft_event_receipt FOREIGN KEY (draft_id)
        REFERENCES ai_chat_draft_receipt(draft_id) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE INDEX idx_draft_event_draft ON ai_chat_draft_event(draft_id, id);
CREATE INDEX idx_draft_event_due ON ai_chat_draft_event(state, next_attempt_at, id);

CREATE TABLE ai_notification_delivery (
    actor_id BIGINT NOT NULL,
    key_digest CHAR(64) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    channels VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (actor_id, key_digest)
) ENGINE=InnoDB;

CREATE TABLE ai_notification_channel (
    actor_id BIGINT NOT NULL,
    key_digest CHAR(64) NOT NULL,
    channel_key VARCHAR(24) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    receipt_json MEDIUMTEXT NULL,
    PRIMARY KEY (actor_id, key_digest, channel_key),
    CONSTRAINT fk_notification_channel_delivery FOREIGN KEY (actor_id, key_digest)
        REFERENCES ai_notification_delivery(actor_id, key_digest)
) ENGINE=InnoDB;

ALTER TABLE ai_inspect_report ADD COLUMN output_coverage VARCHAR(16) NULL;
ALTER TABLE ai_inspect_report ADD COLUMN inspection_verdict TEXT NULL;
ALTER TABLE ai_inspect_report ADD COLUMN notification_receipts MEDIUMTEXT NULL;
ALTER TABLE ai_inspect_report ADD COLUMN analysis_deadline DATETIME(6) NULL;
CREATE INDEX idx_air_analysis_deadline ON ai_inspect_report(postprocess_state, analysis_deadline, id);

-- Historical output alone cannot establish transport coverage.
ALTER TABLE job_send_attempt ADD COLUMN result_coverage VARCHAR(16) NULL;
ALTER TABLE ai_chat_submission ADD COLUMN review_incident_ref VARCHAR(32) NULL;

CREATE TABLE ai_ops_inquiry_request (
    actor_id BIGINT NOT NULL,
    key_digest CHAR(64) NOT NULL,
    binding_digest CHAR(64) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    run_id VARCHAR(64) NOT NULL,
    active_binding CHAR(64) NULL,
    state VARCHAR(16) NOT NULL,
    deadline DATETIME(6) NOT NULL,
    reply_id BIGINT NULL,
    PRIMARY KEY (actor_id, key_digest),
    CONSTRAINT uk_ops_inquiry_request_active UNIQUE (active_binding),
    CONSTRAINT uk_ops_inquiry_request_run UNIQUE (run_id),
    CONSTRAINT uk_ops_inquiry_request_reply UNIQUE (reply_id),
    CONSTRAINT ck_ops_inquiry_request_state CHECK (
        (CAST(state AS BINARY(64)) = CAST('RUNNING' AS BINARY(64))
            AND active_binding IS NOT NULL AND CAST(active_binding AS BINARY(256)) = CAST(binding_digest AS BINARY(256))
            AND reply_id IS NULL)
        OR (CAST(state AS BINARY(64)) = CAST('COMPLETED' AS BINARY(64))
            AND active_binding IS NULL AND reply_id IS NOT NULL)
        OR (CAST(state AS BINARY(64)) IN (CAST('FAILED' AS BINARY(64)), CAST('UNKNOWN' AS BINARY(64)))
            AND active_binding IS NULL AND reply_id IS NULL)
    )
) ENGINE=InnoDB;
