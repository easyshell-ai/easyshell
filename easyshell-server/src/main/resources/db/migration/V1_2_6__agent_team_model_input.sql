-- Immutable nonsensitive root/global MODEL input. Historical calls stay unbound.
ALTER TABLE ai_chat_message ADD CONSTRAINT uk_team_message_topic UNIQUE(session_id,topic_id,id);
CREATE TABLE ai_team_model_input (
 id varchar(64) NOT NULL PRIMARY KEY,
 session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL, work_item_id varchar(64) NOT NULL,
 source_message_id bigint NOT NULL, message_cutoff_seq bigint NOT NULL,
 speaker_participant_id varchar(64) NOT NULL, speaker_agent_identity_id varchar(64) NOT NULL,
 template_ref varchar(64) NOT NULL, template_version varchar(64) NOT NULL,
 config_schema_version integer NOT NULL, config_json MEDIUMTEXT NOT NULL,
 input_schema_version integer NOT NULL, input_json MEDIUMTEXT NOT NULL,
 input_digest varchar(64) NOT NULL, config_digest varchar(64) NOT NULL,
 token_counter varchar(64) NOT NULL, input_token_count bigint NOT NULL,
 max_input_tokens bigint NOT NULL, max_output_tokens bigint NOT NULL, timeout_millis bigint NOT NULL,
 created_at datetime(6) NOT NULL,
 CONSTRAINT uk_team_model_input_work UNIQUE(work_item_id),
 CONSTRAINT uk_team_model_input_chain UNIQUE(session_id,topic_id,work_item_id,id,speaker_participant_id,speaker_agent_identity_id),
 CONSTRAINT ck_team_model_input CHECK(message_cutoff_seq>0 AND config_schema_version=1 AND input_schema_version=1
   AND input_token_count>=0 AND max_input_tokens>0 AND input_token_count<=max_input_tokens
   AND max_output_tokens>0 AND timeout_millis>0),
 CONSTRAINT fk_team_model_input_work FOREIGN KEY(session_id,topic_id,work_item_id) REFERENCES ai_team_work_item(session_id,topic_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_model_input_source FOREIGN KEY(session_id,topic_id,source_message_id) REFERENCES ai_chat_message(session_id,topic_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_model_input_speaker FOREIGN KEY(session_id,speaker_participant_id,speaker_agent_identity_id) REFERENCES ai_team_participant(session_id,id,agent_identity_id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;
ALTER TABLE ai_team_call ADD COLUMN model_input_id varchar(64) NULL;
ALTER TABLE ai_team_call ADD CONSTRAINT fk_team_call_model_input FOREIGN KEY(session_id,topic_id,work_item_id,model_input_id,speaker_participant_id,speaker_agent_identity_id) REFERENCES ai_team_model_input(session_id,topic_id,work_item_id,id,speaker_participant_id,speaker_agent_identity_id) ON DELETE RESTRICT ON UPDATE RESTRICT;
