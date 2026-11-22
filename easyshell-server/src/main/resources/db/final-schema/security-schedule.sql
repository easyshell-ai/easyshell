-- H-3 typed scheduled security scans and stable occurrences.
-- Existing script schedules keep task_type values such as inspect/detect/custom and are SCRIPT.
-- SECURITY_SCAN is the only typed value added by H-3; old rows need no rewrite.

ALTER TABLE ai_scheduled_task ADD COLUMN security_policy_json MEDIUMTEXT NULL;
ALTER TABLE ai_scheduled_task ADD COLUMN definition_version INT NOT NULL DEFAULT 1;
CREATE INDEX idx_ai_scheduled_task_type ON ai_scheduled_task (task_type, enabled);

ALTER TABLE ai_schedule_occurrence ADD COLUMN scheduled_for TIMESTAMP(6) NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN definition_version INT NOT NULL DEFAULT 1;
ALTER TABLE ai_schedule_occurrence ADD COLUMN definition_snapshot_json MEDIUMTEXT NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN target_snapshot_json MEDIUMTEXT NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN scan_id BIGINT NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN run_id VARCHAR(64) NULL;
ALTER TABLE ai_schedule_occurrence ADD COLUMN skip_reason VARCHAR(500) NULL;
ALTER TABLE ai_schedule_occurrence DROP CONSTRAINT ck_schedule_occurrence_state;
ALTER TABLE ai_schedule_occurrence ADD CONSTRAINT ck_schedule_occurrence_state CHECK (
    state IN ('CLAIMED','SENT','WAITING','COMPLETED','FAILED','UNKNOWN','CANCELLED','SKIPPED','SKIPPED_OVERLAP'));
CREATE INDEX idx_schedule_occurrence_plan ON ai_schedule_occurrence (scheduled_task_id, scheduled_for, definition_version);
CREATE INDEX idx_schedule_occurrence_scan ON ai_schedule_occurrence (scan_id);
CREATE INDEX idx_schedule_occurrence_run ON ai_schedule_occurrence (run_id);

-- H-1 declared a numeric occurrence id before H-3 made occurrence keys stable text.
ALTER TABLE host_security_scan MODIFY COLUMN occurrence_id VARCHAR(64) NULL;
ALTER TABLE host_security_scan ADD COLUMN active_schedule_key VARCHAR(64) NULL;
ALTER TABLE host_security_scan ADD CONSTRAINT uk_hs_scan_active_schedule UNIQUE (active_schedule_key);
CREATE INDEX idx_hs_scan_scheduled ON host_security_scan (scheduled_task_id, status);
