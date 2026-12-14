-- Existing probes opt in to time-based deletion.
ALTER TABLE monitor_probe ADD COLUMN retention_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE monitor_probe ADD COLUMN retention_days INT NOT NULL DEFAULT 7;
ALTER TABLE monitor_probe ADD COLUMN managed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE monitor_probe ADD COLUMN retired_at TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe ADD CONSTRAINT ck_monitor_retention_days CHECK (retention_days BETWEEN 1 AND 365);
ALTER TABLE monitor_probe_run ADD COLUMN probe_version BIGINT NULL;
ALTER TABLE monitor_probe_run ADD COLUMN lease_until TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN trusted BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX idx_monitor_run_probe_id ON monitor_probe_run(probe_id, id);
CREATE INDEX idx_monitor_run_probe_finished ON monitor_probe_run(probe_id, finished_at, id);
CREATE INDEX idx_monitor_run_probe_status ON monitor_probe_run(probe_id, status, lease_until);
CREATE INDEX idx_monitor_point_probe_recorded ON monitor_metric_point(probe_id, recorded_at, id);

CREATE TABLE monitor_probe_observation (
    probe_id BIGINT NOT NULL PRIMARY KEY,
    probe_version BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    observed_at TIMESTAMP(6) NOT NULL,
    metrics_json MEDIUMTEXT NOT NULL
);

CREATE TABLE monitor_probe_trend (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    probe_id BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    metric_key VARCHAR(64) NOT NULL,
    bucket_start TIMESTAMP(6) NOT NULL,
    unit VARCHAR(32) NULL,
    sample_count BIGINT NOT NULL,
    min_value DOUBLE NOT NULL,
    max_value DOUBLE NOT NULL,
    mean_value DOUBLE NOT NULL,
    latest_value DOUBLE NOT NULL,
    last_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT uq_monitor_trend_bucket UNIQUE (probe_id, probe_version, metric_key, bucket_start)
);
CREATE INDEX idx_monitor_trend_probe_bucket ON monitor_probe_trend(probe_id, bucket_start, id);

CREATE TABLE monitor_retention_settings (
    id INT NOT NULL PRIMARY KEY,
    cleanup_time TIME NOT NULL,
    last_cleaned_on DATE NULL
);
INSERT INTO monitor_retention_settings(id, cleanup_time) VALUES (1, '03:00:00');

CREATE TABLE monitor_probe_dispatch (
    task_id VARCHAR(64) NOT NULL PRIMARY KEY,
    evidence_ref VARCHAR(240) NOT NULL,
    CONSTRAINT fk_monitor_probe_dispatch_task FOREIGN KEY (task_id) REFERENCES task(id) ON DELETE CASCADE
);
