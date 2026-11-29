-- At-most-once host lifecycle action ledger. A row is committed before any frame is
-- written to the authenticated Agent WebSocket; UNKNOWN is never replayed automatically.
CREATE TABLE host_action (
 id VARCHAR(36) NOT NULL PRIMARY KEY,
 agent_id VARCHAR(64) NOT NULL,
 generation BIGINT NOT NULL,
 action VARCHAR(24) NOT NULL,
 status VARCHAR(24) NOT NULL,
 requested_by BIGINT NOT NULL,
 reason VARCHAR(512) NULL,
 created_at TIMESTAMP(6) NOT NULL,
 sent_at TIMESTAMP(6) NULL,
 completed_at TIMESTAMP(6) NULL,
 error VARCHAR(512) NULL,
 KEY idx_host_action_agent_created(agent_id, created_at)
) ENGINE=InnoDB;
