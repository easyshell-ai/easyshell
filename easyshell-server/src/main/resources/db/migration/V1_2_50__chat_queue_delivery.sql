-- Add delivery routing without rewriting the checksum-frozen queue table definition.
-- Existing rows are queued messages; the non-null default backfills them to 'queue'.
ALTER TABLE ai_chat_queued_message ADD COLUMN delivery VARCHAR(16) NOT NULL DEFAULT 'queue';
UPDATE ai_chat_queued_message SET delivery='queue' WHERE delivery IS NULL;
ALTER TABLE ai_chat_queued_message ADD CONSTRAINT ck_chat_queue_delivery CHECK (delivery IN ('queue','steer'));
CREATE INDEX idx_chat_queue_session_delivery ON ai_chat_queued_message(session_id,delivery,state,id);
