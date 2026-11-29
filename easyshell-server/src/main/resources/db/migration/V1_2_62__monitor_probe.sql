-- Platform-side availability and bandwidth probes. Shell probes are intentionally deferred
-- until their execution authorization is designed through the existing dispatch gate.
CREATE TABLE monitor_probe (
    id BIGINT NOT NULL AUTO_INCREMENT,
    name VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    target VARCHAR(512) NOT NULL,
    config_json MEDIUMTEXT NULL,
    interval_seconds INT NOT NULL,
    timeout_seconds INT NOT NULL,
    next_run_at TIMESTAMP(6) NULL,
    last_run_at TIMESTAMP(6) NULL,
    last_status VARCHAR(24) NULL,
    created_by BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    CONSTRAINT ck_monitor_probe_kind CHECK (kind IN ('PING','TCP','HTTP','BANDWIDTH')),
    CONSTRAINT ck_monitor_probe_interval CHECK (interval_seconds BETWEEN 5 AND 86400),
    CONSTRAINT ck_monitor_probe_timeout CHECK (timeout_seconds BETWEEN 1 AND 120)
);
CREATE INDEX idx_monitor_probe_due ON monitor_probe(enabled, next_run_at);
CREATE INDEX idx_monitor_probe_created ON monitor_probe(created_at);

CREATE TABLE monitor_probe_run (
    id BIGINT NOT NULL AUTO_INCREMENT,
    probe_id BIGINT NOT NULL,
    status VARCHAR(24) NOT NULL,
    started_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at TIMESTAMP(6) NULL,
    duration_ms BIGINT NULL,
    error_code VARCHAR(64) NULL,
    message VARCHAR(1024) NULL,
    result_json MEDIUMTEXT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    CONSTRAINT ck_monitor_run_status CHECK (status IN ('RUNNING','HEALTHY','UNHEALTHY','FAILED','UNKNOWN'))
);
CREATE INDEX idx_monitor_run_probe ON monitor_probe_run(probe_id, started_at);
CREATE INDEX idx_monitor_run_status ON monitor_probe_run(status, started_at);

CREATE TABLE monitor_metric_point (
    id BIGINT NOT NULL AUTO_INCREMENT,
    probe_id BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    metric_key VARCHAR(64) NOT NULL,
    value_double DOUBLE NULL,
    value_text VARCHAR(512) NULL,
    unit VARCHAR(32) NULL,
    recorded_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id)
);
CREATE INDEX idx_monitor_metric_probe_time ON monitor_metric_point(probe_id, metric_key, recorded_at);
CREATE INDEX idx_monitor_metric_run ON monitor_metric_point(run_id);
