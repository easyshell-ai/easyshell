-- Historical server capture only; never execution authorization. Old messages remain unannotated.
ALTER TABLE ai_chat_message ADD COLUMN server_target_refs_json MEDIUMTEXT NULL;
