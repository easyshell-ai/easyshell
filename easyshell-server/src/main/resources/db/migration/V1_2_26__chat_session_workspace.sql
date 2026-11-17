-- Workspace is historical organization, not a resource binding or execution authority.
-- Deliberately no FK: deleting a cluster must retain its sessions and original grouping.
-- Existing sessions remain global; do not infer ownership from resource/target bindings.
ALTER TABLE ai_chat_session ADD COLUMN workspace_cluster_id BIGINT NULL;
CREATE INDEX idx_chat_session_workspace ON ai_chat_session (workspace_cluster_id, updated_at);
