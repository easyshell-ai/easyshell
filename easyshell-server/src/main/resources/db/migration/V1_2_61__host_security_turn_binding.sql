-- Bind a scan to the authoritative chat turn; ai_run_id remains the concrete attempt.
ALTER TABLE host_security_scan ADD COLUMN ai_turn_id VARCHAR(64) NULL;
