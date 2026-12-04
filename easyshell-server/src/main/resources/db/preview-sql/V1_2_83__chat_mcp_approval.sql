ALTER TABLE ai_chat_question ADD COLUMN requested_by BIGINT NULL;
ALTER TABLE ai_mcp_invocation ADD COLUMN endpoint VARCHAR(2048) NULL;
