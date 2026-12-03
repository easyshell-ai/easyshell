-- Track post-registration cleanup of the takeover recovery copy. NULL means the
-- replacement has not yet been observed connected, or cleanup has not succeeded.
ALTER TABLE host_provision_attempt ADD COLUMN takeover_backup_cleaned_at TIMESTAMP(6) NULL;
