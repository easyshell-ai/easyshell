-- Cluster-level custom field definitions and per-membership values.
-- A field belongs to one cluster. Values are stored as JSON so text, single-select and
-- multi-select share one validated representation.
CREATE TABLE cluster_custom_field (
    id BIGINT NOT NULL AUTO_INCREMENT,
    cluster_id BIGINT NOT NULL,
    label VARCHAR(64) NOT NULL,
    field_type VARCHAR(16) NOT NULL,
    options_json TEXT NULL,
    required BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (id)
);
CREATE INDEX idx_cluster_custom_field_cluster ON cluster_custom_field(cluster_id, sort_order);

CREATE TABLE cluster_agent_field (
    cluster_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    field_id BIGINT NOT NULL,
    value_json TEXT NOT NULL,
    updated_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (cluster_id, agent_id, field_id)
);
CREATE INDEX idx_cluster_agent_field_agent ON cluster_agent_field(agent_id);
