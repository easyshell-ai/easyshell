ALTER TABLE host_provision_attempt ADD COLUMN finalize_state VARCHAR(24) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_attempts INT NOT NULL DEFAULT 0;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_error VARCHAR(128) NULL;
ALTER TABLE host_provision_attempt ADD COLUMN finalize_started_at TIMESTAMP(6) NULL;
