-- Existing sources keep their legacy consumers and do not grant Shell access.
ALTER TABLE monitor_probe ADD COLUMN trigger_mode VARCHAR(12) NOT NULL DEFAULT 'LEGACY';
ALTER TABLE monitor_probe ADD COLUMN trigger_cutover_run_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE monitor_probe ADD COLUMN collection_revision BIGINT NOT NULL DEFAULT 1;
ALTER TABLE monitor_probe ADD COLUMN consume_shell_version BIGINT NULL;
ALTER TABLE monitor_probe ADD CONSTRAINT ck_monitor_trigger_mode CHECK (trigger_mode IN ('LEGACY', 'SHADOW', 'ACTIVE'));

-- A null evaluation state leaves historical and unconsumed runs out of the queue.
ALTER TABLE monitor_probe_run ADD COLUMN collection_revision BIGINT NOT NULL DEFAULT 1;
ALTER TABLE monitor_probe_run ADD COLUMN evaluation_state VARCHAR(12) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN evaluate_after TIMESTAMP(6) NULL;
ALTER TABLE monitor_probe_run ADD COLUMN evaluation_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE monitor_probe_run ADD COLUMN reading_valid BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE monitor_probe_run ADD CONSTRAINT ck_monitor_run_evaluation CHECK (evaluation_state IN ('PENDING', 'DONE', 'FAILED'));
CREATE INDEX idx_monitor_run_evaluation_due ON monitor_probe_run(evaluation_state, evaluate_after, id);
CREATE INDEX idx_monitor_run_evaluation_order ON monitor_probe_run(probe_id, evaluation_state, id);

CREATE TABLE monitor_trigger (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    probe_id BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    collection_revision BIGINT NOT NULL DEFAULT 1,
    owner_id BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    name VARCHAR(128) NOT NULL,
    metric VARCHAR(64) NOT NULL,
    unit VARCHAR(32) NULL,
    comparator VARCHAR(8) NOT NULL,
    threshold DOUBLE NOT NULL,
    consecutive INT NOT NULL DEFAULT 1,
    recovery_threshold DOUBLE NULL,
    recovery_consecutive INT NOT NULL DEFAULT 1,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    retired BOOLEAN NOT NULL DEFAULT FALSE,
    after_run_id BIGINT NOT NULL DEFAULT 0,
    last_run_id BIGINT NOT NULL DEFAULT 0,
    hit_count INT NOT NULL DEFAULT 0,
    clear_count INT NOT NULL DEFAULT 0,
    firing BOOLEAN NOT NULL DEFAULT FALSE,
    episode BIGINT NOT NULL DEFAULT 0,
    last_fired_at TIMESTAMP(6) NULL,
    last_recovered_at TIMESTAMP(6) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_monitor_trigger_probe ON monitor_trigger(probe_id, retired, id);

CREATE TABLE monitor_subscription (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    trigger_id BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    destination VARCHAR(100) NOT NULL,
    scope_key VARCHAR(96) NOT NULL DEFAULT 'SOURCE',
    authorized_metric VARCHAR(64) NOT NULL,
    binding_revision BIGINT NOT NULL DEFAULT 1,
    plan_id BIGINT NULL,
    agent_id VARCHAR(64) NULL,
    generation BIGINT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    retired BOOLEAN NOT NULL DEFAULT FALSE,
    after_run_id BIGINT NOT NULL DEFAULT 0,
    last_episode BIGINT NOT NULL DEFAULT 0,
    incident_id BIGINT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_monitor_subscription_scope UNIQUE (trigger_id, destination, scope_key)
);
CREATE INDEX idx_monitor_subscription_plan ON monitor_subscription(plan_id, retired, trigger_id);

CREATE TABLE monitor_trigger_change (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    trigger_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    action VARCHAR(32) NOT NULL,
    snapshot_json MEDIUMTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_monitor_trigger_change ON monitor_trigger_change(trigger_id, version);

CREATE TABLE monitor_subscription_change (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    subscription_id BIGINT NOT NULL,
    version BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    action VARCHAR(32) NOT NULL,
    snapshot_json MEDIUMTEXT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
CREATE INDEX idx_monitor_subscription_change ON monitor_subscription_change(subscription_id, version);

CREATE TABLE monitor_trigger_request (
    actor_id BIGINT NOT NULL,
    request_key VARCHAR(96) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    trigger_id BIGINT NOT NULL,
    PRIMARY KEY (actor_id, request_key)
);

ALTER TABLE ai_ops_plan ADD COLUMN wake_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE ai_ops_plan ADD COLUMN wake_version BIGINT NOT NULL DEFAULT 1;
ALTER TABLE ai_ops_signal_state ADD COLUMN after_run_id BIGINT NOT NULL DEFAULT 0;

-- Legacy incidents have no subscription. A pause changes version but not binding identity.
ALTER TABLE ai_ops_incident ADD COLUMN subscription_id BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN subscription_version BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN binding_revision BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN trigger_id BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN trigger_version BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN trigger_episode BIGINT NULL;
ALTER TABLE ai_ops_incident ADD COLUMN wake_version BIGINT NULL;
ALTER TABLE ai_ops_incident ADD CONSTRAINT uq_ai_ops_incident_episode UNIQUE (subscription_id, binding_revision, trigger_episode);

CREATE TABLE monitor_delivery (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    subscription_id BIGINT NOT NULL,
    subscription_version BIGINT NOT NULL,
    binding_revision BIGINT NOT NULL,
    trigger_version BIGINT NOT NULL,
    episode BIGINT NOT NULL,
    run_id BIGINT NOT NULL,
    edge VARCHAR(16) NOT NULL,
    payload_json MEDIUMTEXT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    available_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    attempts INT NOT NULL DEFAULT 0,
    error VARCHAR(256) NULL,
    CONSTRAINT ck_monitor_delivery_edge CHECK (edge IN ('FIRING', 'RECOVERED')),
    CONSTRAINT uq_monitor_delivery_edge UNIQUE (subscription_id, binding_revision, episode, edge)
);
CREATE INDEX idx_monitor_delivery_due ON monitor_delivery(status, available_at, id);
