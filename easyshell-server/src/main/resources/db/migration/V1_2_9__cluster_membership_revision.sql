-- Scope freshness is independent of the permanent resource_ai_agent identity.
ALTER TABLE cluster ADD COLUMN membership_revision bigint NOT NULL DEFAULT 1;
