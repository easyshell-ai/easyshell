-- Runtime metadata reported by the Agent (build, capabilities, effective config).
-- No secret material is stored here; agent tokens and private keys remain outside this table.
ALTER TABLE agent ADD COLUMN runtime_json MEDIUMTEXT NULL;
ALTER TABLE agent ADD COLUMN runtime_updated_at TIMESTAMP(6) NULL;
