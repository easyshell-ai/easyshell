-- No backfill from today's host identity: historical jobs do not prove an installation generation.
ALTER TABLE job ADD COLUMN target_generation BIGINT NULL;
ALTER TABLE job ADD COLUMN bound_required BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE job ADD CONSTRAINT ck_job_target_generation CHECK (target_generation IS NULL OR target_generation > 0);
ALTER TABLE job ADD CONSTRAINT ck_job_bound_generation CHECK (bound_required = FALSE OR target_generation IS NOT NULL);
ALTER TABLE task_target_snapshot_item ADD CONSTRAINT uq_send_snapshot_identity UNIQUE (task_id, agent_id, generation);
ALTER TABLE job ADD CONSTRAINT fk_job_send_snapshot FOREIGN KEY (task_id, agent_id, target_generation)
    REFERENCES task_target_snapshot_item (task_id, agent_id, generation);
ALTER TABLE job ADD CONSTRAINT uq_send_job_identity UNIQUE (id, task_id, agent_id, target_generation);

-- One immutable send claim per job. SEND_STARTED commits BEFORE touching the socket.
-- No recovery path transitions a claim back to sendable. UNKNOWN is reconciled by evidence only.
CREATE TABLE job_send_attempt (
    job_id VARCHAR(64) NOT NULL PRIMARY KEY,
    attempt_id VARCHAR(64) NOT NULL UNIQUE,
    task_id VARCHAR(64) NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    connection_id VARCHAR(64) NOT NULL,
    auth_kind VARCHAR(16) NOT NULL,
    state VARCHAR(24) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    lease_until DATETIME(6) NOT NULL,
    finished_at DATETIME(6) NULL,
    result_status INT NULL,
    result_exit_code INT NULL,
    result_output MEDIUMTEXT NULL,
    INDEX idx_job_send_connection (connection_id, state),
    INDEX idx_job_send_expiry (state, lease_until),
    CONSTRAINT fk_send_job_identity FOREIGN KEY (job_id, task_id, agent_id, generation)
        REFERENCES job (id, task_id, agent_id, target_generation),
    CONSTRAINT fk_send_task FOREIGN KEY (task_id) REFERENCES task (id),
    CONSTRAINT ck_send_generation CHECK (generation > 0),
    CONSTRAINT ck_send_deadline CHECK (lease_until > started_at),
    CONSTRAINT ck_send_result_shape CHECK (
        (state IN ('SEND_STARTED','UNKNOWN') AND finished_at IS NULL AND result_status IS NULL AND result_exit_code IS NULL AND result_output IS NULL)
        OR (state = 'RESULT' AND finished_at IS NOT NULL AND finished_at >= started_at AND result_status IS NOT NULL AND result_status IN (2,3,4)))
);
