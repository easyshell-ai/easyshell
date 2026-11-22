-- H-3B durable security notifications. One row per event/channel; no logs, scripts or secrets.
-- The unique key is the dedupe boundary: replay and repeated observations never push twice.
CREATE TABLE host_security_notification (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id VARCHAR(128) NOT NULL,
    scan_id BIGINT NULL,
    finding_id BIGINT NULL,
    severity VARCHAR(16) NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    channel VARCHAR(32) NOT NULL,
    dedupe_key VARCHAR(191) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    sent_at TIMESTAMP(6) NULL,
    last_error VARCHAR(500) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_hs_notification_dedupe UNIQUE (dedupe_key, channel),
    CONSTRAINT fk_hs_notification_scan FOREIGN KEY (scan_id) REFERENCES host_security_scan (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_hs_notification_finding FOREIGN KEY (finding_id) REFERENCES host_security_finding (id)
        ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT ck_hs_notification_severity CHECK (severity IN ('HIGH','MEDIUM','LOW')),
    CONSTRAINT ck_hs_notification_status CHECK (status IN ('PENDING','DELIVERED','FAILED','UNKNOWN','SKIPPED')),
    CONSTRAINT ck_hs_notification_attempt CHECK (attempt >= 0)
);
CREATE INDEX idx_hs_notification_scan ON host_security_notification (scan_id, created_at);
CREATE INDEX idx_hs_notification_event ON host_security_notification (event_id);
CREATE INDEX idx_hs_notification_status ON host_security_notification (status, created_at);

-- Waiting expiry is a business terminal state, not a successful scan. Confirmation expiry never
-- revives the old intent.
ALTER TABLE ai_schedule_occurrence DROP CONSTRAINT ck_schedule_occurrence_state;
ALTER TABLE ai_schedule_occurrence ADD CONSTRAINT ck_schedule_occurrence_state CHECK (
    state IN ('CLAIMED','SENT','WAITING','COMPLETED','FAILED','UNKNOWN','CANCELLED','SKIPPED',
              'SKIPPED_OVERLAP','PARTIAL','WAITING_EXPIRED'));

ALTER TABLE host_security_scan_target DROP CONSTRAINT ck_hs_scan_target_state;
ALTER TABLE host_security_scan_target ADD CONSTRAINT ck_hs_scan_target_state CHECK (
    state IN ('PENDING','RUNNING','COMPLETED','FAILED','WAITING','CANCELLED','PARTIAL'));
