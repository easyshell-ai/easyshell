-- Status monitor scans only hosts whose heartbeat crossed the unstable threshold.
CREATE INDEX idx_agent_status_heartbeat ON agent(status, last_heartbeat);
