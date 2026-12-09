-- Old continuations have no recorded successor; only new admissions bind one.
ALTER TABLE ai_chat_continuation ADD COLUMN successor_run_id VARCHAR(64) NULL;
CREATE UNIQUE INDEX uk_chat_continuation_successor ON ai_chat_continuation (successor_run_id);
