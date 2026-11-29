-- Unified root/child sessions. No participant/topic/consultation/budget placeholders.
CREATE TABLE resource_ai_agent (id VARCHAR(64) NOT NULL PRIMARY KEY,resource_type VARCHAR(16) NOT NULL,resource_id VARCHAR(64) NOT NULL,resource_generation BIGINT NOT NULL,display_name VARCHAR(128) NOT NULL,template_key VARCHAR(50) NOT NULL,archived BOOLEAN NOT NULL DEFAULT FALSE,created_at DATETIME(6) NOT NULL,CONSTRAINT uk_resource_ai_identity UNIQUE(resource_type,resource_id,resource_generation),CONSTRAINT ck_resource_ai_generation CHECK((resource_type='HOST' AND resource_generation>0) OR (resource_type='CLUSTER' AND resource_generation=0))) ENGINE=InnoDB;
ALTER TABLE ai_chat_session ADD COLUMN resource_agent_id VARCHAR(64) NULL;
ALTER TABLE ai_chat_session ADD CONSTRAINT fk_ai_chat_session_resource FOREIGN KEY(resource_agent_id) REFERENCES resource_ai_agent(id) ON DELETE RESTRICT ON UPDATE RESTRICT;
CREATE INDEX idx_ai_chat_session_resource ON ai_chat_session(resource_agent_id);
ALTER TABLE ai_chat_session ADD COLUMN workspace_cluster_id BIGINT NULL;
CREATE INDEX idx_chat_session_workspace ON ai_chat_session(workspace_cluster_id,updated_at);
ALTER TABLE ai_chat_session ADD COLUMN archived_at DATETIME(6) NULL;
ALTER TABLE ai_chat_message ADD COLUMN server_tool_results_json MEDIUMTEXT NULL;
ALTER TABLE ai_chat_message ADD COLUMN server_target_refs_json MEDIUMTEXT NULL;
-- No parent FK: released history may already reference a missing parent. Do not invent it.
CREATE INDEX idx_chat_session_parent ON ai_chat_session(parent_session_id);
ALTER TABLE agent_definitions DROP COLUMN max_iterations;
CREATE TABLE ai_chat_run_snapshot (run_order BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,run_id VARCHAR(64) NOT NULL,session_id VARCHAR(64) NOT NULL,status VARCHAR(32) NOT NULL,oldest_sequence BIGINT NOT NULL,latest_sequence BIGINT NOT NULL,content LONGTEXT NOT NULL,content_truncated BOOLEAN NOT NULL,events_json LONGTEXT NOT NULL,finished BOOLEAN NOT NULL,assistant_message_id BIGINT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),CONSTRAINT uk_chat_run_recovery_id UNIQUE(run_id),CONSTRAINT ck_chat_run_recovery_watermark CHECK(latest_sequence>=0 AND oldest_sequence>=1 AND oldest_sequence<=latest_sequence+1));
CREATE INDEX idx_chat_run_recovery_session ON ai_chat_run_snapshot(session_id,created_at,run_order);
CREATE TABLE ai_chat_attachment (id VARCHAR(36) NOT NULL PRIMARY KEY,original_name VARCHAR(255) NOT NULL,media_type VARCHAR(100) NOT NULL,size_bytes BIGINT NOT NULL,uploader_user_id BIGINT NOT NULL,session_id VARCHAR(64) NULL,message_id BIGINT NULL,extracted_text MEDIUMTEXT NOT NULL,created_at TIMESTAMP(6) NOT NULL,CONSTRAINT ck_chat_attachment_size CHECK(size_bytes>0),CONSTRAINT ck_chat_attachment_binding CHECK(message_id IS NULL OR session_id IS NOT NULL));
CREATE INDEX idx_chat_attachment_session ON ai_chat_attachment(session_id,created_at);
CREATE INDEX idx_chat_attachment_message ON ai_chat_attachment(message_id,created_at);
CREATE TABLE ai_chat_actual_usage (invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,session_id VARCHAR(64) NOT NULL,agent_identity_id VARCHAR(64) NULL,provider VARCHAR(256) NULL,model VARCHAR(256) NULL,started_at DATETIME(6) NOT NULL,outcome VARCHAR(16) NOT NULL,input_tokens BIGINT NULL,output_tokens BIGINT NULL,CONSTRAINT ck_chat_actual_usage_outcome CHECK(outcome IN ('RUNNING','REPORTED','UNKNOWN','NOT_SENT')),CONSTRAINT ck_chat_actual_usage_tokens CHECK((outcome='REPORTED' AND input_tokens IS NOT NULL AND output_tokens IS NOT NULL AND input_tokens>=0 AND output_tokens>=0 AND input_tokens<=9223372036854775807-output_tokens) OR (outcome<>'REPORTED' AND input_tokens IS NULL AND output_tokens IS NULL)));
CREATE INDEX idx_chat_actual_usage_time ON ai_chat_actual_usage(started_at,invocation_id);
CREATE INDEX idx_chat_actual_usage_session ON ai_chat_actual_usage(session_id,started_at);
CREATE INDEX idx_chat_actual_usage_agent ON ai_chat_actual_usage(agent_identity_id,started_at);
-- STARTED includes interruption/uncertainty: it is never made sendable by recovery.
CREATE TABLE ai_resource_tool_call (invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,intent_digest VARCHAR(64) NOT NULL,state VARCHAR(16) NOT NULL,result_text MEDIUMTEXT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),CONSTRAINT ck_resource_tool_call_state CHECK(state IN ('STARTED','SUCCEEDED')),CONSTRAINT ck_resource_tool_call_result CHECK(state<>'STARTED' OR result_text IS NULL));
-- Reservations survive process loss; UNKNOWN never permits redispatch. Only digests are stored.
CREATE TABLE ai_chat_submission (
    user_id BIGINT NOT NULL,
    key_digest VARCHAR(64) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL,
    run_id VARCHAR(64) NULL,
    session_id VARCHAR(64) NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT pk_chat_submission PRIMARY KEY (user_id, key_digest),
    CONSTRAINT ck_chat_submission_state CHECK (
        (state = 'UNKNOWN' AND run_id IS NULL AND session_id IS NULL)
        OR (state = 'ASSOCIATED' AND run_id IS NOT NULL AND session_id IS NOT NULL)
    )
);

CREATE TABLE ai_chat_question (id VARCHAR(64) NOT NULL PRIMARY KEY,session_id VARCHAR(64) NOT NULL,run_id VARCHAR(64) NULL,request_type VARCHAR(16) NOT NULL,question_text VARCHAR(2000) NOT NULL,schema_json MEDIUMTEXT NOT NULL,state VARCHAR(16) NOT NULL,request_version BIGINT NOT NULL DEFAULT 1,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),expires_at TIMESTAMP(6) NOT NULL,resolved_at TIMESTAMP(6) NULL,resolved_by BIGINT NULL,answer_json MEDIUMTEXT NULL,CONSTRAINT ck_ai_chat_question_state CHECK(state IN ('PENDING','ANSWERED','REJECTED','SKIPPED','EXPIRED','CANCELLED')),CONSTRAINT ck_ai_chat_question_version CHECK(request_version>=1));
CREATE INDEX idx_ai_chat_question_session ON ai_chat_question(session_id,state,created_at);
CREATE INDEX idx_ai_chat_question_expiry ON ai_chat_question(state,expires_at);

CREATE TABLE ai_chat_work_state (user_id BIGINT NOT NULL,session_id VARCHAR(64) NOT NULL,state VARCHAR(16) NOT NULL,started_at TIMESTAMP(6) NULL,done_at TIMESTAMP(6) NULL,viewed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),PRIMARY KEY(user_id,session_id),CONSTRAINT ck_chat_work_state CHECK(state IN ('IDLE','IN_WORK','DONE')));
CREATE INDEX idx_chat_work_user_state ON ai_chat_work_state(user_id,state,updated_at);
CREATE INDEX idx_chat_work_session ON ai_chat_work_state(session_id,user_id);

CREATE TABLE ai_chat_notification (id VARCHAR(64) NOT NULL,user_id BIGINT NOT NULL,session_id VARCHAR(64) NULL,group_session_id VARCHAR(64) NULL,run_id VARCHAR(64) NULL,request_id VARCHAR(64) NULL,kind VARCHAR(32) NOT NULL,title VARCHAR(200) NOT NULL,body VARCHAR(500) NULL,state VARCHAR(16) NOT NULL DEFAULT 'UNREAD',dedupe_key VARCHAR(191) NOT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),read_at TIMESTAMP(6) NULL,PRIMARY KEY(id),CONSTRAINT uk_chat_notification_dedupe UNIQUE(user_id,dedupe_key),CONSTRAINT ck_chat_notification_state CHECK(state IN ('UNREAD','READ')));
CREATE INDEX idx_chat_notification_user ON ai_chat_notification(user_id,state,created_at);
CREATE INDEX idx_chat_notification_session ON ai_chat_notification(session_id,user_id);

CREATE TABLE ai_project_knowledge (id VARCHAR(64) NOT NULL,workspace_cluster_id BIGINT NOT NULL DEFAULT 0,kind VARCHAR(16) NOT NULL,title VARCHAR(200) NOT NULL,body TEXT NULL,parent_plan_id VARCHAR(64) NULL,completed BOOLEAN NOT NULL DEFAULT FALSE,depends_on_json VARCHAR(2000) NULL,origin_session_id VARCHAR(64) NULL,linked_session_id VARCHAR(64) NULL,version BIGINT NOT NULL DEFAULT 1,created_by BIGINT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),PRIMARY KEY(id),CONSTRAINT ck_project_knowledge_kind CHECK(kind IN ('NOTE','PLAN','TODO')));
CREATE INDEX idx_project_knowledge_scope ON ai_project_knowledge(workspace_cluster_id,kind,updated_at);
CREATE INDEX idx_project_knowledge_plan ON ai_project_knowledge(parent_plan_id);
CREATE TABLE ai_session_knowledge_pin (user_id BIGINT NOT NULL,session_id VARCHAR(64) NOT NULL,knowledge_id VARCHAR(64) NOT NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),PRIMARY KEY(user_id,session_id,knowledge_id));
CREATE INDEX idx_session_knowledge_pin_session ON ai_session_knowledge_pin(session_id,user_id);
CREATE INDEX idx_session_summary_embedding ON ai_session_summary(embedding_id);
CREATE TABLE ai_chat_continuation (id VARCHAR(64) NOT NULL PRIMARY KEY,session_id VARCHAR(64) NOT NULL,user_id BIGINT NOT NULL,suspended_run_id VARCHAR(64) NOT NULL,loop_kind VARCHAR(16) NOT NULL,wait_kind VARCHAR(24) NOT NULL,wait_ref VARCHAR(64) NOT NULL,pending_tool_call_id VARCHAR(128) NOT NULL,pending_tool_name VARCHAR(128) NOT NULL,state VARCHAR(16) NOT NULL,version BIGINT NOT NULL DEFAULT 1,payload_version INT NOT NULL DEFAULT 1,payload_json LONGTEXT NULL,context_fingerprint VARCHAR(64) NOT NULL,answer_json LONGTEXT NULL,parent_continuation_id VARCHAR(64) NULL,created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),expires_at TIMESTAMP(6) NOT NULL,resolved_at TIMESTAMP(6) NULL,CONSTRAINT uk_chat_continuation_wait_ref UNIQUE(wait_ref),CONSTRAINT ck_chat_continuation_loop CHECK(loop_kind IN ('MAIN','SUBAGENT','PLANNER','PLAN_CONFIRM')),CONSTRAINT ck_chat_continuation_wait CHECK(wait_kind IN ('QUESTION','RISK_CONFIRMATION','REPEATED_CALL','PLAN_CONFIRMATION')),CONSTRAINT ck_chat_continuation_state CHECK(state IN ('WAITING','READY','RESUMING','RESUMED','CANCELLED','EXPIRED','INTERRUPTED','STALE')),CONSTRAINT ck_chat_continuation_version CHECK(version>=1));
CREATE INDEX idx_chat_continuation_session ON ai_chat_continuation(session_id,state);
CREATE INDEX idx_chat_continuation_expiry ON ai_chat_continuation(state,expires_at);
