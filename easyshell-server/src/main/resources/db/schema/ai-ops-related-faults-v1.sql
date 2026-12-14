ALTER TABLE ai_ops_rule ADD COLUMN related_rule_id BIGINT;
CREATE INDEX idx_ai_ops_rule_related ON ai_ops_rule(plan_id, related_rule_id);

CREATE TABLE ai_ops_fault_group (
    plan_id BIGINT NOT NULL,
    root_rule_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    generation BIGINT NOT NULL,
    incident_id BIGINT,
    correlated BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (plan_id, root_rule_id, agent_id, generation)
);

INSERT INTO ai_ops_fault_group(plan_id, root_rule_id, agent_id, generation, incident_id)
SELECT plan_id, rule_id, agent_id, generation, MAX(id)
FROM ai_ops_incident
WHERE rule_id IS NOT NULL AND agent_id IS NOT NULL AND generation IS NOT NULL
GROUP BY plan_id, rule_id, agent_id, generation;

CREATE TABLE ai_ops_fault_signal (
    incident_id BIGINT NOT NULL,
    rule_id BIGINT NOT NULL,
    probe_id BIGINT NOT NULL,
    probe_version BIGINT NOT NULL,
    binding_version BIGINT NOT NULL,
    latest_json MEDIUMTEXT NOT NULL,
    recovery_json MEDIUMTEXT,
    recovered_at TIMESTAMP(6),
    PRIMARY KEY (incident_id, rule_id),
    INDEX idx_ai_ops_fault_signal_probe (probe_id, incident_id)
);
