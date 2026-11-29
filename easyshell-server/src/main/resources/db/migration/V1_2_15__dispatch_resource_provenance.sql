-- Historical V1 confirmations remain explicitly GLOBAL with no guessed resource binding.
ALTER TABLE dispatch_confirmation ADD COLUMN signature_version integer NOT NULL DEFAULT 1;
ALTER TABLE dispatch_confirmation ADD COLUMN provenance_json MEDIUMTEXT NULL;
ALTER TABLE task ADD COLUMN provenance_json MEDIUMTEXT NULL;
ALTER TABLE dispatch_confirmation ADD CONSTRAINT ck_dispatch_confirmation_provenance
    CHECK ((signature_version = 1 AND provenance_json IS NULL)
        OR (signature_version = 2 AND provenance_json IS NOT NULL));
