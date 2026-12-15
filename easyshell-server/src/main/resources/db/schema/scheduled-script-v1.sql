-- No backfill: neither a legacy time bucket nor a security scan is a new script claim.
ALTER TABLE ai_scheduled_task MODIFY COLUMN target_ids VARCHAR(4096) NOT NULL;
ALTER TABLE task MODIFY COLUMN target_agent_ids TEXT NULL;
ALTER TABLE ai_scheduled_task ADD COLUMN script_due_epoch BIGINT NULL;
CREATE INDEX idx_schedule_script_due ON ai_scheduled_task(script_due_epoch);

-- An attachment timestamp alone cannot distinguish a remove/re-add at the same clock tick.
ALTER TABLE tag ADD COLUMN membership_revision BIGINT NOT NULL DEFAULT 1;
ALTER TABLE tag ADD CONSTRAINT ck_tag_membership_revision CHECK (membership_revision > 0);

-- The existing slot key and state check remain authoritative for both kinds of schedule.
ALTER TABLE ai_schedule_occurrence ADD COLUMN planned_epoch BIGINT NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN active_schedule_id BIGINT NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN next_check_at TIMESTAMP(6) NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN pending_task_id VARCHAR(64) NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN current_wave INT NOT NULL DEFAULT 0;
ALTER TABLE ai_schedule_occurrence ADD COLUMN halted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE ai_schedule_occurrence ADD CONSTRAINT uk_schedule_occurrence_active UNIQUE (active_schedule_id);
ALTER TABLE ai_schedule_occurrence ADD CONSTRAINT uk_schedule_occurrence_pending UNIQUE (pending_task_id);
CREATE INDEX idx_schedule_occurrence_report ON ai_schedule_occurrence(report_id);
CREATE INDEX idx_schedule_occurrence_task_id ON ai_schedule_occurrence(task_id);
CREATE INDEX idx_schedule_occurrence_state ON ai_schedule_occurrence(scheduled_task_id,state,planned_epoch);
CREATE INDEX idx_schedule_occurrence_due ON ai_schedule_occurrence(next_check_at,id);
CREATE INDEX idx_air_status_id ON ai_inspect_report(status,id);
CREATE INDEX idx_air_postprocess_state_id ON ai_inspect_report(postprocess_state,id);

CREATE TABLE ai_schedule_reservation (
    resource_key VARCHAR(128) NOT NULL,
    occurrence_id VARCHAR(64) NOT NULL,
    PRIMARY KEY (resource_key)
);
CREATE INDEX idx_schedule_reservation_occurrence ON ai_schedule_reservation(occurrence_id);

CREATE TABLE ai_schedule_wave (
    job_id VARCHAR(64) NOT NULL,
    occurrence_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    wave_no INT NOT NULL,
    released BOOLEAN NOT NULL DEFAULT FALSE,
    deadline TIMESTAMP(6) NULL,
    PRIMARY KEY (job_id)
);
CREATE INDEX idx_schedule_wave_occurrence ON ai_schedule_wave(occurrence_id,wave_no);
CREATE INDEX idx_schedule_wave_task ON ai_schedule_wave(task_id);
