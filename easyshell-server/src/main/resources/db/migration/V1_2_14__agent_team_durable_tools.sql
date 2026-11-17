-- Companion to the existing MODEL ledger, never an independent admission authority.
-- For directed plans all targets share the first admitted typed target's budget root.
CREATE TABLE ai_team_tool_policy (
 work_item_id varchar(64) NOT NULL PRIMARY KEY, policy_version integer NOT NULL,
 source_message_id bigint NOT NULL, source_reception_id varchar(64) NOT NULL,
 max_root_calls integer NOT NULL, created_at datetime(6) NOT NULL,
 parent_policy_work_item_id varchar(64) NULL,
 CONSTRAINT fk_team_tool_policy_parent FOREIGN KEY(parent_policy_work_item_id) REFERENCES ai_team_tool_policy(work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_policy_work FOREIGN KEY(work_item_id) REFERENCES ai_team_work_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_policy_message FOREIGN KEY(source_message_id) REFERENCES ai_chat_message(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_policy_reception FOREIGN KEY(source_reception_id) REFERENCES ai_team_reception_operation(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT ck_team_tool_policy CHECK(policy_version=1 AND max_root_calls=32)
) ENGINE=InnoDB;
CREATE TABLE ai_team_tool_budget (
 root_work_item_id varchar(64) NOT NULL PRIMARY KEY,
 max_calls integer NOT NULL, admitted_calls integer NOT NULL DEFAULT 0,
 reserved_calls integer NOT NULL DEFAULT 0, consumed_calls integer NOT NULL DEFAULT 0,
 CONSTRAINT fk_team_tool_budget_root FOREIGN KEY(root_work_item_id) REFERENCES ai_team_work_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_budget_policy FOREIGN KEY(root_work_item_id) REFERENCES ai_team_tool_policy(work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT ck_team_tool_budget CHECK(max_calls BETWEEN 1 AND 128 AND admitted_calls>=0 AND admitted_calls<=max_calls
   AND reserved_calls>=0 AND consumed_calls>=0 AND admitted_calls=reserved_calls+consumed_calls)
) ENGINE=InnoDB;
CREATE TABLE ai_team_tool_work_usage (
 work_item_id varchar(64) NOT NULL PRIMARY KEY, budget_root_work_item_id varchar(64) NOT NULL,
 admitted_calls integer NOT NULL DEFAULT 0, reserved_calls integer NOT NULL DEFAULT 0, consumed_calls integer NOT NULL DEFAULT 0,
 CONSTRAINT fk_team_tool_usage_work FOREIGN KEY(work_item_id) REFERENCES ai_team_work_item(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_usage_policy FOREIGN KEY(work_item_id) REFERENCES ai_team_tool_policy(work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_usage_budget FOREIGN KEY(budget_root_work_item_id) REFERENCES ai_team_tool_budget(root_work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT ck_team_tool_usage CHECK(admitted_calls>=0 AND reserved_calls>=0 AND consumed_calls>=0 AND admitted_calls=reserved_calls+consumed_calls)
) ENGINE=InnoDB;
CREATE TABLE ai_team_tool_call (
 id varchar(64) NOT NULL PRIMARY KEY, session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL,
 work_item_id varchar(64) NOT NULL, run_id varchar(64) NOT NULL, parent_call_id varchar(64) NOT NULL,
 budget_root_work_item_id varchar(64) NOT NULL, provider_tool_call_id varchar(128) NOT NULL,
 tool_name varchar(128) NOT NULL, tool_version varchar(32) NOT NULL, intent_digest varchar(64) NOT NULL,
 state varchar(16) NOT NULL, revision bigint NOT NULL DEFAULT 0,
 task_id varchar(64) NULL, confirmation_task_id varchar(64) NULL,
 result_text MEDIUMTEXT NULL, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL,
 CONSTRAINT uk_team_tool_provider UNIQUE(parent_call_id,provider_tool_call_id),
 CONSTRAINT uk_team_tool_task UNIQUE(task_id),
 CONSTRAINT uk_team_tool_confirmation UNIQUE(confirmation_task_id),
 CONSTRAINT fk_team_tool_parent FOREIGN KEY(session_id,topic_id,work_item_id,run_id,parent_call_id) REFERENCES ai_team_call(session_id,topic_id,work_item_id,run_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_budget FOREIGN KEY(budget_root_work_item_id) REFERENCES ai_team_tool_budget(root_work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_usage FOREIGN KEY(work_item_id) REFERENCES ai_team_tool_work_usage(work_item_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_task FOREIGN KEY(task_id) REFERENCES task(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_tool_confirmation FOREIGN KEY(confirmation_task_id) REFERENCES task(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT ck_team_tool_call CHECK(state IN ('RESERVED','STARTED','SUCCEEDED','FAILED','UNKNOWN') AND revision>=0
   AND CHAR_LENGTH(intent_digest)=64 AND CHAR_LENGTH(tool_name)>0 AND CHAR_LENGTH(provider_tool_call_id)>0
   AND ((state IN ('RESERVED','STARTED') AND result_text IS NULL AND task_id IS NULL AND confirmation_task_id IS NULL)
     OR state IN ('SUCCEEDED','FAILED','UNKNOWN'))
   AND NOT(task_id IS NOT NULL AND confirmation_task_id IS NOT NULL))
) ENGINE=InnoDB;
CREATE INDEX ix_team_tool_session ON ai_team_tool_call(session_id,created_at,id);
CREATE INDEX ix_team_tool_recovery ON ai_team_tool_call(state,updated_at);
CREATE TABLE ai_team_tool_model_usage (
 parent_call_id varchar(64) NOT NULL PRIMARY KEY,
 admitted_calls integer NOT NULL DEFAULT 0, reserved_calls integer NOT NULL DEFAULT 0, consumed_calls integer NOT NULL DEFAULT 0,
 CONSTRAINT fk_team_tool_model_parent FOREIGN KEY(parent_call_id) REFERENCES ai_team_call(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT ck_team_tool_model_usage CHECK(admitted_calls>=0 AND reserved_calls>=0 AND consumed_calls>=0 AND admitted_calls=reserved_calls+consumed_calls)
) ENGINE=InnoDB;
