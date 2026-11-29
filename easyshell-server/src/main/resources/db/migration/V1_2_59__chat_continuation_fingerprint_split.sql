-- Separate security-critical authorization identity from rebindable runtime/tool catalog drift.
ALTER TABLE ai_chat_continuation ADD COLUMN authorization_digest CHAR(64) NULL;
ALTER TABLE ai_chat_continuation ADD COLUMN runtime_digest CHAR(64) NULL;
