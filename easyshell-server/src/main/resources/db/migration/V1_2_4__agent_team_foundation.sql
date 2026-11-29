-- P3a foundation only: no model, consultation, work item, run or call ledger.
-- Existing authors/bindings/ordering are intentionally not inferred or backfilled.
ALTER TABLE ai_chat_session ADD COLUMN mode varchar(16) NOT NULL DEFAULT 'DIRECT';
ALTER TABLE ai_chat_session ADD COLUMN coordinator_participant_id varchar(64) NULL;
ALTER TABLE ai_chat_session ADD COLUMN revision bigint NOT NULL DEFAULT 0;
ALTER TABLE ai_chat_session ADD COLUMN archived_at datetime(6) NULL;
ALTER TABLE ai_chat_session ADD COLUMN last_message_seq bigint NOT NULL DEFAULT 0;
ALTER TABLE ai_chat_session ADD COLUMN last_event_seq bigint NOT NULL DEFAULT 0;
ALTER TABLE ai_chat_session ADD COLUMN team_schema_version integer NULL;
ALTER TABLE ai_chat_session ADD COLUMN team_enabled_at datetime(6) NULL;
ALTER TABLE ai_chat_session ADD CONSTRAINT ck_team_session CHECK (
    mode IN ('DIRECT','GROUP') AND revision >= 0 AND last_message_seq >= 0 AND last_event_seq >= 0
    AND (team_schema_version IS NULL OR team_schema_version = 1)
    AND (team_enabled_at IS NULL OR (team_schema_version IS NOT NULL AND team_schema_version = 1 AND coordinator_participant_id IS NOT NULL)));

CREATE TABLE ai_team_identity (
    id varchar(64) NOT NULL PRIMARY KEY,
    kind varchar(16) NOT NULL,
    registration_key varchar(128) NOT NULL,
    resource_agent_id varchar(64) NULL,
    template_ref varchar(64) NULL,
    state varchar(16) NOT NULL,
    display_name varchar(128) NOT NULL,
    revision bigint NOT NULL DEFAULT 0,
    created_at datetime(6) NOT NULL,
    CONSTRAINT uk_team_identity_registration UNIQUE (registration_key),
    CONSTRAINT uk_team_identity_resource UNIQUE (resource_agent_id),
    CONSTRAINT uk_team_identity_kind UNIQUE (id,kind),
    CONSTRAINT uk_team_identity_resource_kind UNIQUE (id,kind,resource_agent_id),
    CONSTRAINT ck_team_identity CHECK (revision >= 0 AND state IN ('ACTIVE','UNAVAILABLE') AND (
        (kind='PROFESSIONAL' AND resource_agent_id IS NULL) OR
        (kind='RESOURCE' AND resource_agent_id IS NOT NULL))),
    CONSTRAINT fk_team_identity_resource FOREIGN KEY (resource_agent_id) REFERENCES resource_ai_agent(id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

CREATE TABLE ai_team_participant (
    id varchar(64) NOT NULL PRIMARY KEY,
    session_id varchar(64) NOT NULL,
    kind varchar(16) NOT NULL,
    user_id bigint NULL,
    agent_identity_id varchar(64) NULL,
    agent_identity_kind varchar(16) NULL,
    resource_agent_id varchar(64) NULL,
    template_ref varchar(64) NULL,
    role varchar(32) NOT NULL,
    state varchar(16) NOT NULL,
    display_name_snapshot varchar(128) NOT NULL,
    joined_at datetime(6) NOT NULL,
    left_at datetime(6) NULL,
    revision bigint NOT NULL DEFAULT 0,
    active_user_id bigint GENERATED ALWAYS AS (CASE WHEN state <> 'LEFT' THEN user_id ELSE NULL END),
    active_agent_identity_id varchar(64) GENERATED ALWAYS AS (CASE WHEN state <> 'LEFT' THEN agent_identity_id ELSE NULL END),
    CONSTRAINT uk_team_participant_session UNIQUE (session_id,id),
    CONSTRAINT uk_team_participant_actor UNIQUE (session_id,id,agent_identity_id),
    CONSTRAINT uk_team_active_user UNIQUE (session_id,active_user_id),
    CONSTRAINT uk_team_active_agent UNIQUE (session_id,active_agent_identity_id),
    CONSTRAINT ck_team_participant CHECK (revision >= 0 AND state IN ('ACTIVE','LEFT','UNAVAILABLE')
        AND ((state='LEFT' AND left_at IS NOT NULL) OR (state<>'LEFT' AND left_at IS NULL)) AND (
        (kind='USER' AND user_id IS NOT NULL AND agent_identity_id IS NULL AND agent_identity_kind IS NULL
            AND resource_agent_id IS NULL AND template_ref IS NULL AND role='USER') OR
        (kind='AGENT' AND user_id IS NULL AND agent_identity_id IS NOT NULL AND agent_identity_kind IS NOT NULL AND (
            (agent_identity_kind='PROFESSIONAL' AND resource_agent_id IS NULL AND role IN ('COORDINATOR','EXPERT')) OR
            (agent_identity_kind='RESOURCE' AND resource_agent_id IS NOT NULL AND role IN ('COORDINATOR','RESOURCE_REPRESENTATIVE')))))),
    CONSTRAINT fk_team_participant_session FOREIGN KEY (session_id) REFERENCES ai_chat_session(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_participant_identity FOREIGN KEY (agent_identity_id,agent_identity_kind) REFERENCES ai_team_identity(id,kind) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_participant_resource FOREIGN KEY (agent_identity_id,agent_identity_kind,resource_agent_id) REFERENCES ai_team_identity(id,kind,resource_agent_id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

ALTER TABLE ai_chat_session ADD CONSTRAINT fk_team_session_coordinator FOREIGN KEY (id,coordinator_participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;

CREATE TABLE ai_team_topic (
    id varchar(64) NOT NULL PRIMARY KEY,
    session_id varchar(64) NOT NULL,
    title varchar(128) NOT NULL,
    coordinator_participant_id varchar(64) NOT NULL,
    state varchar(16) NOT NULL,
    revision bigint NOT NULL DEFAULT 0,
    created_at datetime(6) NOT NULL,
    updated_at datetime(6) NOT NULL,
    CONSTRAINT uk_team_topic_session UNIQUE (session_id,id),
    CONSTRAINT ck_team_topic CHECK (state IN ('OPEN','PAUSED','CLOSED') AND revision >= 0),
    CONSTRAINT fk_team_topic_session FOREIGN KEY (session_id) REFERENCES ai_chat_session(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_topic_coordinator FOREIGN KEY (session_id,coordinator_participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

CREATE TABLE ai_team_reception_operation (
    id varchar(64) NOT NULL PRIMARY KEY,
    session_id varchar(64) NOT NULL,
    requester_user_id bigint NOT NULL,
    operation_type varchar(32) NOT NULL,
    idempotency_key_digest varchar(64) NOT NULL,
    lookup_digest_version integer NOT NULL,
    request_digest varchar(64) NOT NULL,
    request_digest_version integer NOT NULL,
    status varchar(16) NOT NULL,
    result_schema_version integer NULL,
    result_json MEDIUMTEXT NULL,
    error_json MEDIUMTEXT NULL,
    created_at datetime(6) NOT NULL,
    updated_at datetime(6) NOT NULL,
    idempotency_expires_at datetime(6) NOT NULL,
    apply_deadline_at datetime(6) NOT NULL,
    revision bigint NOT NULL DEFAULT 0,
    create_requester_user_id bigint GENERATED ALWAYS AS (CASE WHEN operation_type='CREATE_SESSION' THEN requester_user_id ELSE NULL END),
    create_idempotency_key_digest varchar(64) GENERATED ALWAYS AS (CASE WHEN operation_type='CREATE_SESSION' THEN idempotency_key_digest ELSE NULL END),
    CONSTRAINT uk_team_reception_session UNIQUE (session_id,id),
    CONSTRAINT uk_team_reception_sender UNIQUE (session_id,id,requester_user_id),
    CONSTRAINT uk_team_reception_key UNIQUE (requester_user_id,operation_type,session_id,idempotency_key_digest),
    CONSTRAINT uk_team_create_reception_key UNIQUE (create_requester_user_id,create_idempotency_key_digest),
    CONSTRAINT ck_team_reception CHECK (revision >= 0 AND lookup_digest_version > 0 AND request_digest_version > 0
        AND operation_type IN ('SEND_MESSAGE','CREATE_SESSION','INVITE_PARTICIPANT','LEAVE_PARTICIPANT','CREATE_TOPIC','ARCHIVE_SESSION','PAUSE_TOPIC','RESUME_TOPIC')
        AND ((status='ACCEPTED' AND result_json IS NULL AND error_json IS NULL AND result_schema_version IS NULL)
          OR (status='APPLIED' AND result_json IS NOT NULL AND error_json IS NULL AND result_schema_version IS NOT NULL AND result_schema_version > 0)
          OR (status='REJECTED' AND result_json IS NULL AND error_json IS NOT NULL))),
    CONSTRAINT fk_team_reception_session FOREIGN KEY (session_id) REFERENCES ai_chat_session(id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

CREATE TABLE ai_team_event (
    id varchar(64) NOT NULL PRIMARY KEY,
    session_id varchar(64) NOT NULL,
    seq bigint NOT NULL,
    schema_version integer NOT NULL,
    type varchar(64) NOT NULL,
    topic_id varchar(64) NULL,
    actor_kind varchar(16) NOT NULL,
    actor_user_id bigint NULL,
    actor_participant_id varchar(64) NULL,
    actor_agent_identity_id varchar(64) NULL,
    actor_producer varchar(32) NULL,
    actor_display_name_snapshot varchar(128) NULL,
    payload_json MEDIUMTEXT NOT NULL,
    occurred_at datetime(6) NOT NULL,
    published_at datetime(6) NULL,
    publish_attempts integer NOT NULL DEFAULT 0,
    CONSTRAINT uk_team_event_seq UNIQUE (session_id,seq),
    CONSTRAINT uk_team_event_session UNIQUE (session_id,id),
    CONSTRAINT uk_team_event_producer UNIQUE (session_id,id,actor_producer),
    CONSTRAINT ck_team_event CHECK (seq > 0 AND schema_version = 1 AND publish_attempts >= 0
        AND type IN ('message.created','participant.changed','topic.changed','reception.changed','error') AND (
        (actor_kind='USER' AND actor_user_id IS NOT NULL AND actor_participant_id IS NULL AND actor_agent_identity_id IS NULL AND actor_producer IS NULL) OR
        (actor_kind='AGENT' AND actor_user_id IS NULL AND actor_participant_id IS NOT NULL AND actor_agent_identity_id IS NOT NULL AND actor_producer IS NULL) OR
        (actor_kind='SYSTEM' AND actor_user_id IS NULL AND actor_participant_id IS NULL AND actor_agent_identity_id IS NULL AND actor_producer IS NOT NULL AND actor_producer IN ('ORCHESTRATOR','PLATFORM_ADAPTER','SESSION_SERVICE')))),
    CONSTRAINT fk_team_event_session FOREIGN KEY (session_id) REFERENCES ai_chat_session(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_event_topic FOREIGN KEY (session_id,topic_id) REFERENCES ai_team_topic(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_event_actor FOREIGN KEY (session_id,actor_participant_id,actor_agent_identity_id) REFERENCES ai_team_participant(session_id,id,agent_identity_id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;

ALTER TABLE ai_chat_message ADD COLUMN message_seq bigint NULL;
ALTER TABLE ai_chat_message ADD COLUMN topic_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN kind varchar(32) NULL;
ALTER TABLE ai_chat_message ADD COLUMN reply_to_message_id bigint NULL;
ALTER TABLE ai_chat_message ADD COLUMN initiator_user_id bigint NULL;
ALTER TABLE ai_chat_message ADD COLUMN payload_schema_version integer NULL;
ALTER TABLE ai_chat_message ADD COLUMN payload_json MEDIUMTEXT NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_kind varchar(16) NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_user_id bigint NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_participant_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_agent_identity_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_producer varchar(32) NULL;
ALTER TABLE ai_chat_message ADD COLUMN sender_display_name_snapshot varchar(128) NULL;
ALTER TABLE ai_chat_message ADD COLUMN provenance_type varchar(32) NULL;
ALTER TABLE ai_chat_message ADD COLUMN reception_operation_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN source_event_id varchar(64) NULL;
ALTER TABLE ai_chat_message ADD COLUMN legacy_message_id bigint NULL;
ALTER TABLE ai_chat_message ADD CONSTRAINT uk_team_message_session UNIQUE (session_id,id);
ALTER TABLE ai_chat_message ADD CONSTRAINT uk_team_message_seq UNIQUE (session_id,message_seq);
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_topic FOREIGN KEY (session_id,topic_id) REFERENCES ai_team_topic(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_reply FOREIGN KEY (session_id,reply_to_message_id) REFERENCES ai_chat_message(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_reception FOREIGN KEY (session_id,reception_operation_id,sender_user_id) REFERENCES ai_team_reception_operation(session_id,id,requester_user_id) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT fk_team_message_source FOREIGN KEY (session_id,source_event_id,sender_producer) REFERENCES ai_team_event(session_id,id,actor_producer) ON DELETE RESTRICT ON UPDATE RESTRICT;
ALTER TABLE ai_chat_message ADD CONSTRAINT ck_team_message CHECK (
    (provenance_type IS NULL AND message_seq IS NULL AND topic_id IS NULL AND kind IS NULL AND reply_to_message_id IS NULL
        AND initiator_user_id IS NULL AND payload_schema_version IS NULL AND payload_json IS NULL
        AND sender_kind IS NULL AND sender_user_id IS NULL AND sender_participant_id IS NULL AND sender_agent_identity_id IS NULL
        AND sender_producer IS NULL AND sender_display_name_snapshot IS NULL AND reception_operation_id IS NULL AND source_event_id IS NULL AND legacy_message_id IS NULL)
    OR (provenance_type IS NOT NULL AND message_seq IS NOT NULL AND message_seq > 0 AND topic_id IS NOT NULL
        AND kind IS NOT NULL AND kind IN ('TEXT','PROGRESS','PLAN_PROPOSAL','DECISION_REFERENCE','RESULT') AND payload_schema_version IS NOT NULL AND payload_schema_version = 1 AND (
        (provenance_type='USER_SUBMISSION' AND sender_kind IS NOT NULL AND sender_kind='USER' AND sender_user_id IS NOT NULL
            AND sender_participant_id IS NULL AND sender_agent_identity_id IS NULL AND sender_producer IS NULL
            AND reception_operation_id IS NOT NULL AND source_event_id IS NULL AND legacy_message_id IS NULL) OR
        (provenance_type='SYSTEM_EVENT' AND sender_kind IS NOT NULL AND sender_kind='SYSTEM' AND sender_producer IS NOT NULL
            AND sender_producer IN ('ORCHESTRATOR','PLATFORM_ADAPTER','SESSION_SERVICE') AND source_event_id IS NOT NULL
            AND sender_user_id IS NULL AND sender_participant_id IS NULL AND sender_agent_identity_id IS NULL AND reception_operation_id IS NULL AND legacy_message_id IS NULL) OR
        (provenance_type='LEGACY_UNATTRIBUTED' AND legacy_message_id IS NOT NULL
            AND sender_kind IS NULL AND sender_user_id IS NULL AND sender_participant_id IS NULL AND sender_agent_identity_id IS NULL
            AND sender_producer IS NULL AND sender_display_name_snapshot IS NULL AND reception_operation_id IS NULL AND source_event_id IS NULL))));

CREATE TABLE ai_team_message_mention (
    session_id varchar(64) NOT NULL,
    message_id bigint NOT NULL,
    participant_id varchar(64) NOT NULL,
    purpose varchar(16) NOT NULL,
    ordinal integer NOT NULL,
    PRIMARY KEY (message_id,participant_id),
    CONSTRAINT uk_team_mention_ordinal UNIQUE (message_id,ordinal),
    CONSTRAINT ck_team_mention CHECK (purpose='ADDRESS' AND ordinal >= 0),
    CONSTRAINT fk_team_mention_message FOREIGN KEY (session_id,message_id) REFERENCES ai_chat_message(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_team_mention_participant FOREIGN KEY (session_id,participant_id) REFERENCES ai_team_participant(session_id,id) ON DELETE RESTRICT ON UPDATE RESTRICT
) ENGINE=InnoDB;
