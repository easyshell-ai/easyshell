ALTER TABLE agent ADD COLUMN lifecycle_state VARCHAR(32) NULL;
ALTER TABLE host_managed_install ADD COLUMN registration_verified_at TIMESTAMP(6) NULL;
