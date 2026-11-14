-- B4 immutable captured membership version. Global rows remain NULL; HOST uses 0.
-- Scope 2 / input 3 / facts 1 qualification and guard replacement follow in 11_1.
ALTER TABLE ai_team_work_item ADD COLUMN scope_membership_revision bigint NULL;
ALTER TABLE cluster ADD CONSTRAINT ck_cluster_membership_revision CHECK (membership_revision > 0);
