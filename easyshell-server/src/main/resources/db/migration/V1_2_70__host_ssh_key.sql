-- Per-host SSH host key pin for trust-on-first-use.
-- Existing managed installs already carry the observed fingerprint; backfill it so
-- upgraded hosts keep their established trust without re-accepting the key.
ALTER TABLE host_credential ADD COLUMN host_key_sha256 VARCHAR(64) NULL;

UPDATE host_credential c
SET host_key_sha256 = (
    SELECT i.host_key_sha256
    FROM host_managed_install i
    WHERE i.credential_id = c.id
      AND i.host_key_sha256 IS NOT NULL
    ORDER BY i.created_at DESC, i.id DESC
    LIMIT 1
)
WHERE c.host_key_sha256 IS NULL;
