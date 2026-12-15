ALTER TABLE monitor_probe ADD COLUMN raw_run_count BIGINT NULL;
ALTER TABLE monitor_probe_run ADD COLUMN run_intent VARCHAR(16) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN intent_key VARCHAR(96) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN scheduled_for TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN dispatch_state VARCHAR(12) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN next_check_at TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN send_deadline TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN result_deadline TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN dispatch_actor_id BIGINT NULL;
ALTER TABLE monitor_probe_run ADD COLUMN dispatch_agent_id VARCHAR(64) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN dispatch_generation BIGINT NULL;
ALTER TABLE monitor_probe_run ADD COLUMN dispatch_timeout INT NULL;
ALTER TABLE monitor_probe_run ADD COLUMN bound_task_id VARCHAR(64) NULL;
ALTER TABLE monitor_probe_run ADD CONSTRAINT uq_monitor_run_slot UNIQUE (probe_id, scheduled_for);
ALTER TABLE monitor_probe_run ADD CONSTRAINT uq_monitor_run_intent UNIQUE (probe_id, intent_key);
ALTER TABLE monitor_probe_run ADD CONSTRAINT ck_monitor_run_dispatch CHECK (dispatch_state IN ('UNBOUND','BOUND','UNKNOWN','SETTLED','LEGACY'));
CREATE INDEX idx_monitor_run_dispatch_due ON monitor_probe_run(dispatch_state, next_check_at, id);
CREATE INDEX idx_monitor_run_dispatch_target ON monitor_probe_run(dispatch_agent_id, dispatch_state);
CREATE INDEX idx_monitor_run_dispatch_probe ON monitor_probe_run(probe_id, dispatch_state);

-- The original dispatch table has rows without a recoverable run identity.
ALTER TABLE monitor_probe_dispatch ADD COLUMN run_id BIGINT NULL;
ALTER TABLE monitor_probe_dispatch ADD COLUMN job_id VARCHAR(64) NULL;
ALTER TABLE monitor_probe_dispatch ADD COLUMN agent_id VARCHAR(64) NULL;
ALTER TABLE monitor_probe_dispatch ADD COLUMN generation BIGINT NULL;
ALTER TABLE monitor_probe_dispatch ADD COLUMN send_deadline TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_dispatch ADD CONSTRAINT uq_monitor_dispatch_run UNIQUE (run_id);
ALTER TABLE monitor_probe_dispatch ADD CONSTRAINT uq_monitor_dispatch_job UNIQUE (job_id);
ALTER TABLE monitor_probe_dispatch ADD CONSTRAINT fk_monitor_dispatch_job
    FOREIGN KEY (job_id,task_id,agent_id,generation) REFERENCES job(id,task_id,agent_id,target_generation);
ALTER TABLE monitor_probe_dispatch ADD CONSTRAINT ck_monitor_dispatch_complete CHECK (
    (run_id IS NULL AND job_id IS NULL AND agent_id IS NULL AND generation IS NULL AND send_deadline IS NULL)
    OR (run_id IS NOT NULL AND job_id IS NOT NULL AND agent_id IS NOT NULL AND generation IS NOT NULL AND send_deadline IS NOT NULL));
ALTER TABLE monitor_probe_run ADD CONSTRAINT fk_monitor_run_dispatch FOREIGN KEY (bound_task_id) REFERENCES monitor_probe_dispatch(task_id);

-- Admission is serialized only for the short insert transaction, never across dispatch or execution.
CREATE TABLE monitor_shell_window (id INT NOT NULL PRIMARY KEY);
INSERT INTO monitor_shell_window(id) VALUES (1);

-- Never infer a successful run/job association from a historical task name or a timestamp.
UPDATE monitor_probe_run SET dispatch_state='LEGACY'
WHERE status='RUNNING' AND EXISTS (SELECT 1 FROM monitor_probe p WHERE p.id=monitor_probe_run.probe_id AND p.kind='SHELL');
UPDATE monitor_probe_run SET run_intent='TRIAL'
WHERE EXISTS (SELECT 1 FROM monitor_probe p WHERE p.id=monitor_probe_run.probe_id AND p.kind='SHELL'
    AND p.managed=TRUE AND p.enabled=FALSE AND p.version=monitor_probe_run.probe_version);
INSERT INTO monitor_probe_run(probe_id,probe_version,run_intent,status,dispatch_state,error_code)
SELECT p.id,p.version,'UPGRADE','RUNNING','LEGACY','LEGACY_SEND_UNKNOWN' FROM monitor_probe p
LEFT JOIN monitor_probe_run r ON r.probe_id=p.id AND r.dispatch_state='LEGACY'
WHERE p.kind='SHELL' AND r.id IS NULL AND EXISTS (
    SELECT 1 FROM monitor_probe_dispatch d JOIN task t ON t.id=d.task_id
    LEFT JOIN job j ON j.task_id=d.task_id LEFT JOIN job_send_attempt a ON a.job_id=j.id
    WHERE d.evidence_ref LIKE CONCAT('monitor_probe:',p.id,':%')
      AND (j.status IN (0,1,6) OR t.status=7 OR a.state IN ('SEND_STARTED','UNKNOWN')));
UPDATE monitor_probe_run SET next_check_at=CURRENT_TIMESTAMP(6) WHERE dispatch_state='LEGACY';
