-- Agent runtime metadata for version, build, capabilities and effective configuration.
-- This is a diagnostic snapshot only; authorization still uses agent_bound_key/host_identity.
ALTER TABLE agent ADD COLUMN runtime_json MEDIUMTEXT NULL;
ALTER TABLE agent ADD COLUMN runtime_updated_at TIMESTAMP(6) NULL;
