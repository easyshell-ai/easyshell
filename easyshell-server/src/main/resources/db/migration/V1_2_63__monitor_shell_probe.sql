-- Shell probes and alert policy. Shell execution is dispatched only through the existing
-- TaskService risk gate under MONITOR_PROBE authority.
ALTER TABLE monitor_probe ADD COLUMN target_agent_id VARCHAR(64) NULL;
ALTER TABLE monitor_probe ADD COLUMN target_generation BIGINT NULL;
ALTER TABLE monitor_probe ADD COLUMN script_content MEDIUMTEXT NULL;
ALTER TABLE monitor_probe ADD COLUMN result_contract_json MEDIUMTEXT NULL;
ALTER TABLE monitor_probe ADD COLUMN alert_json MEDIUMTEXT NULL;
ALTER TABLE monitor_probe ADD COLUMN alert_state VARCHAR(16) NULL;
