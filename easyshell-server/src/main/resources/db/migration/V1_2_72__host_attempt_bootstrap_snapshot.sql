-- Freeze the bound bootstrap session on the attempt row. A retry may refresh the
-- credential's session before the worker starts; the worker must consume the exact
-- session that was validated when the attempt was queued.
ALTER TABLE host_provision_attempt ADD COLUMN bootstrap_session_id VARCHAR(36) NULL;
