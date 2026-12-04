ALTER TABLE ai_knowledge_base DROP CONSTRAINT chk_ai_knowledge_base_scope;
ALTER TABLE ai_knowledge_base ADD CONSTRAINT chk_ai_knowledge_base_scope CHECK (scope IN ('SYSTEM','USER','SHARED'));
