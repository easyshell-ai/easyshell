-- Provenance captured before a takeover moves the old installation aside. The old Agent
-- identity is retired only after the replacement has registered successfully.
ALTER TABLE host_provision_attempt ADD COLUMN takeover_old_agent_id VARCHAR(64) NULL;
