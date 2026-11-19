-- Memory retrieval loads session summaries in one batch by embedding_id.
CREATE INDEX idx_session_summary_embedding ON ai_session_summary(embedding_id);
