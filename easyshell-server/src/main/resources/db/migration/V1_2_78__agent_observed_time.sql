ALTER TABLE agent ADD COLUMN last_heartbeat_epoch_ms BIGINT NULL;
ALTER TABLE agent ADD COLUMN registered_epoch_ms BIGINT NULL;
CREATE INDEX idx_agent_status_heartbeat_epoch ON agent(status, last_heartbeat_epoch_ms);
