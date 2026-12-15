-- No backfill: registration and old telemetry do not prove a measurement for this generation.
ALTER TABLE agent ADD COLUMN metric_generation BIGINT NULL;
ALTER TABLE agent ADD COLUMN metric_sample_id VARCHAR(64) NULL;
ALTER TABLE agent ADD COLUMN metric_sampled_at TIMESTAMP(6) NULL;
ALTER TABLE agent ADD COLUMN metric_received_at TIMESTAMP(6) NULL;

ALTER TABLE monitor_probe ADD CONSTRAINT ck_monitor_probe_kind
    CHECK (kind IN ('PING','TCP','HTTP','BANDWIDTH','SHELL','HEARTBEAT','CLUSTER'));
-- Display only. Legacy runs can supply a sample, but coverage starts with the first passive window.
ALTER TABLE monitor_probe ADD COLUMN sample_at TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe ADD COLUMN sample_revision BIGINT NULL;
ALTER TABLE monitor_probe ADD COLUMN sample_trusted BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE monitor_probe ADD COLUMN coverage_revision BIGINT NULL;
ALTER TABLE monitor_probe ADD COLUMN coverage_expected INT NULL;
ALTER TABLE monitor_probe ADD COLUMN coverage_count INT NULL;
CREATE INDEX idx_monitor_passive_due ON monitor_probe(kind,enabled,retired_at,next_run_at,id);
ALTER TABLE monitor_trigger ADD COLUMN member_state_json MEDIUMTEXT NULL;
-- Null preserves per-sample evaluation. Checkpoint only the selected field, never the raw output.
ALTER TABLE monitor_trigger ADD COLUMN window_seconds INT NULL;
ALTER TABLE monitor_trigger ADD COLUMN window_state_json MEDIUMTEXT NULL;
ALTER TABLE monitor_trigger ADD COLUMN window_run_id BIGINT NULL;
ALTER TABLE monitor_trigger ADD CONSTRAINT ck_monitor_trigger_window CHECK (window_seconds BETWEEN 5 AND 86400);
-- A passive run may be materialized after a resume from a measurement taken before it.
ALTER TABLE monitor_trigger ADD COLUMN measure_after TIMESTAMP(6) NULL;
ALTER TABLE monitor_subscription ADD COLUMN measure_after TIMESTAMP(6) NULL;

-- A short-lived reservation may be unbound inside the creating transaction.
CREATE TABLE monitor_passive_slot (
    owner_id BIGINT NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    probe_id BIGINT NULL,
    PRIMARY KEY (owner_id,fingerprint),
    CONSTRAINT uq_monitor_passive_probe UNIQUE (probe_id)
);
