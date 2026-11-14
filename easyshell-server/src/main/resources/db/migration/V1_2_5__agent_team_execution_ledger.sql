-- B1: root-only MODEL ledger. No runnable admission is enabled by this migration.
CREATE TABLE ai_team_work_item (
 id varchar(64) NOT NULL PRIMARY KEY,
 session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL,
 parent_work_item_id varchar(64) NULL, root_work_item_id varchar(64) NOT NULL,
 depth integer NOT NULL DEFAULT 0, consultation_round integer NOT NULL DEFAULT 0,
 recipient_participant_id varchar(64) NOT NULL, coordinator_participant_id varchar(64) NOT NULL,
 execution_owner_id varchar(64) NOT NULL, initiator_user_id bigint NOT NULL,
 state varchar(16) NOT NULL, outcome varchar(16) NULL, revision bigint NOT NULL DEFAULT 0,
 active_run_id varchar(64) NULL,
 scope_snapshot_id varchar(64) NOT NULL, scope_schema_version integer NOT NULL,
 scope_digest varchar(64) NOT NULL, scope_captured_at datetime(6) NOT NULL, scope_snapshot_json MEDIUMTEXT NOT NULL,
 binding_resource_agent_id varchar(64) NULL, parent_scope_snapshot_id varchar(64) NULL,
 budget_schema_version integer NOT NULL DEFAULT 1, budget_json MEDIUMTEXT NOT NULL,
 max_model_calls bigint NOT NULL, max_tool_calls bigint NOT NULL DEFAULT 0, max_tokens bigint NOT NULL,
 max_depth integer NOT NULL DEFAULT 0, max_rounds integer NOT NULL DEFAULT 0,
 max_children bigint NOT NULL DEFAULT 0, max_calls bigint NOT NULL,
 children_admitted_total bigint NOT NULL DEFAULT 0, calls_admitted_total bigint NOT NULL DEFAULT 0,
 rounds_started_total integer NOT NULL DEFAULT 0,
 reserved_model_calls bigint NOT NULL DEFAULT 0, reserved_tool_calls bigint NOT NULL DEFAULT 0, reserved_tokens bigint NOT NULL DEFAULT 0,
 consumed_model_calls bigint NOT NULL DEFAULT 0, consumed_tool_calls bigint NOT NULL DEFAULT 0, consumed_tokens bigint NOT NULL DEFAULT 0,
 budget_revision bigint NOT NULL DEFAULT 0, deadline_at datetime(6) NOT NULL,
 lease_owner_id varchar(64) NULL, lease_expires_at datetime(6) NULL, fence_token bigint NOT NULL DEFAULT 0,
 created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL,
 CONSTRAINT uk_team_work_chain UNIQUE(session_id,topic_id,id),
 CONSTRAINT uk_team_work_session UNIQUE(session_id,id),
 CONSTRAINT uk_team_work_scope UNIQUE(session_id,id,scope_snapshot_id),
 CONSTRAINT uk_team_scope_snapshot UNIQUE(scope_snapshot_id),
 CONSTRAINT ck_team_work_shape CHECK(parent_work_item_id IS NULL AND parent_scope_snapshot_id IS NULL
   AND root_work_item_id=id AND depth=0 AND consultation_round=0 AND max_depth=0 AND max_rounds=0
   AND max_children=0 AND children_admitted_total=0 AND rounds_started_total=0
   AND scope_schema_version=1 AND budget_schema_version=1 AND revision>=0 AND budget_revision>=0 AND fence_token>=0
   AND max_model_calls>0 AND max_calls>0 AND max_calls<=max_model_calls AND max_tokens>0
   AND max_tool_calls=0 AND reserved_tool_calls=0 AND consumed_tool_calls=0
   AND calls_admitted_total>=0 AND calls_admitted_total<=max_calls
   AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls
   AND reserved_tokens>=0 AND consumed_tokens>=0
   AND ((lease_owner_id IS NULL AND lease_expires_at IS NULL) OR (lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL AND fence_token>0))
   AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN'))
     OR (state IN ('QUEUED','RUNNING','WAITING_USER','PAUSED','CANCELLING') AND outcome IS NULL))
   AND (state IN ('QUEUED','FINISHED') OR active_run_id IS NOT NULL)),
 CONSTRAINT fk_team_work_topic FOREIGN KEY(session_id,topic_id) REFERENCES ai_team_topic(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_work_recipient FOREIGN KEY(session_id,recipient_participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_work_coordinator FOREIGN KEY(session_id,coordinator_participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_work_owner FOREIGN KEY(session_id,execution_owner_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_work_binding FOREIGN KEY(binding_resource_agent_id) REFERENCES resource_ai_agent(id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

CREATE TABLE ai_team_run (
 id varchar(64) NOT NULL PRIMARY KEY, session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL,
 work_item_id varchar(64) NOT NULL, attempt integer NOT NULL,
 state varchar(16) NOT NULL, outcome varchar(16) NULL, revision bigint NOT NULL DEFAULT 0,
 created_at datetime(6) NOT NULL, started_at datetime(6) NULL, finished_at datetime(6) NULL, pending_refs_json MEDIUMTEXT NULL,
 active_work_item_id varchar(64) GENERATED ALWAYS AS (CASE WHEN state<>'FINISHED' THEN work_item_id ELSE NULL END),
 CONSTRAINT uk_team_run_attempt UNIQUE(work_item_id,attempt),
 CONSTRAINT uk_team_run_active UNIQUE(active_work_item_id),
 CONSTRAINT uk_team_run_chain UNIQUE(session_id,topic_id,work_item_id,id),
 CONSTRAINT uk_team_run_work UNIQUE(session_id,work_item_id,id),
 CONSTRAINT ck_team_run CHECK(attempt>0 AND revision>=0
   AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN') AND finished_at IS NOT NULL)
     OR (state IN ('QUEUED','RUNNING','WAITING_USER','PAUSED','CANCELLING') AND outcome IS NULL AND finished_at IS NULL))
   AND (state<>'RUNNING' OR started_at IS NOT NULL)),
 CONSTRAINT fk_team_run_work FOREIGN KEY(session_id,topic_id,work_item_id) REFERENCES ai_team_work_item(session_id,topic_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;
ALTER TABLE ai_team_work_item ADD CONSTRAINT fk_team_work_active_run FOREIGN KEY(session_id,id,active_run_id) REFERENCES ai_team_run(session_id,work_item_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE TABLE ai_team_call (
 id varchar(64) NOT NULL PRIMARY KEY, session_id varchar(64) NOT NULL, topic_id varchar(64) NOT NULL,
 work_item_id varchar(64) NOT NULL, run_id varchar(64) NOT NULL,
 parent_call_id varchar(64) NULL, retry_of_call_id varchar(64) NULL,
 call_kind varchar(16) NOT NULL, status varchar(16) NOT NULL, revision bigint NOT NULL DEFAULT 0,
 scope_snapshot_id varchar(64) NOT NULL, admission_fence bigint NOT NULL,
 speaker_participant_id varchar(64) NOT NULL, speaker_agent_identity_id varchar(64) NOT NULL,
 requester_participant_id varchar(64) NOT NULL, request_digest varchar(64) NOT NULL,
 provider_tool_call_id varchar(128) NULL,
 reservation_id varchar(64) NOT NULL, reserved_model_calls bigint NOT NULL,
 reserved_tool_calls bigint NOT NULL DEFAULT 0, reserved_tokens bigint NOT NULL,
 settlement_state varchar(16) NOT NULL, settled_model_calls bigint NOT NULL DEFAULT 0,
 settled_tool_calls bigint NOT NULL DEFAULT 0, settled_tokens bigint NOT NULL DEFAULT 0,
 settlement_revision bigint NOT NULL DEFAULT 0, usage_revision bigint NOT NULL DEFAULT 0,
 usage_status varchar(16) NOT NULL DEFAULT 'UNKNOWN',
 created_at datetime(6) NOT NULL, started_at datetime(6) NULL, finished_at datetime(6) NULL,
 error_reason varchar(64) NULL, result_ref_json MEDIUMTEXT NULL, usage_json MEDIUMTEXT NULL,
 CONSTRAINT uk_team_call_session UNIQUE(session_id,id),
 CONSTRAINT uk_team_call_chain UNIQUE(session_id,topic_id,work_item_id,run_id,id),
 CONSTRAINT uk_team_call_speaker UNIQUE(session_id,topic_id,work_item_id,run_id,id,speaker_participant_id,speaker_agent_identity_id),
 CONSTRAINT uk_team_call_reservation UNIQUE(reservation_id),
 CONSTRAINT ck_team_call CHECK(call_kind='MODEL' AND parent_call_id IS NULL AND revision>=0 AND admission_fence>0
   AND reserved_model_calls=1 AND reserved_tool_calls=0 AND reserved_tokens>0
   AND settled_model_calls>=0 AND settled_model_calls<=reserved_model_calls AND settled_tool_calls=0
   AND settled_tokens>=0 AND settlement_revision>=0 AND usage_revision>=0 AND usage_status IN ('UNKNOWN','REPORTED','NOT_SENT')
   AND (usage_status<>'NOT_SENT' OR (status='FAILED' AND settlement_state='SETTLED'
     AND settled_model_calls=1 AND settled_tokens=0 AND settlement_revision>0
     AND finished_at IS NOT NULL AND usage_json IS NOT NULL))
   AND ((settlement_state='RESERVED' AND settled_tokens=0 AND (
          (status='SUCCEEDED' AND settled_model_calls=1 AND settlement_revision>0 AND usage_status='UNKNOWN' AND usage_json IS NOT NULL)
          OR (status IN ('QUEUED','RUNNING','UNKNOWN') AND settlement_revision=0 AND settled_model_calls=0)))
     OR (settlement_state='SETTLED' AND settlement_revision>0))
   AND ((status IN ('QUEUED','RUNNING') AND finished_at IS NULL AND settlement_state='RESERVED')
     OR (status='SUCCEEDED' AND finished_at IS NOT NULL AND settlement_state IN ('RESERVED','SETTLED'))
     OR (status IN ('FAILED','CANCELLED') AND finished_at IS NOT NULL AND settlement_state='SETTLED')
     OR (status='UNKNOWN' AND finished_at IS NOT NULL AND settlement_state='RESERVED'))
   AND (status<>'RUNNING' OR started_at IS NOT NULL)),
 CONSTRAINT fk_team_call_run FOREIGN KEY(session_id,topic_id,work_item_id,run_id) REFERENCES ai_team_run(session_id,topic_id,work_item_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_call_scope FOREIGN KEY(session_id,work_item_id,scope_snapshot_id) REFERENCES ai_team_work_item(session_id,id,scope_snapshot_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_call_speaker FOREIGN KEY(session_id,speaker_participant_id,speaker_agent_identity_id) REFERENCES ai_team_participant(session_id,id,agent_identity_id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_call_requester FOREIGN KEY(session_id,requester_participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
 CONSTRAINT fk_team_call_retry FOREIGN KEY(session_id,retry_of_call_id) REFERENCES ai_team_call(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

ALTER TABLE ai_chat_message ADD COLUMN work_item_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN run_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN call_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_work FOREIGN KEY(session_id,topic_id,work_item_id) REFERENCES ai_team_work_item(session_id,topic_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_run FOREIGN KEY(session_id,topic_id,work_item_id,run_id) REFERENCES ai_team_run(session_id,topic_id,work_item_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_call FOREIGN KEY(session_id,topic_id,work_item_id,run_id,call_id,sender_participant_id,sender_agent_identity_id) REFERENCES ai_team_call(session_id,topic_id,work_item_id,run_id,id,speaker_participant_id,speaker_agent_identity_id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT uk_team_call_message UNIQUE(call_id);
