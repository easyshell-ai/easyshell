-- Permanent AI identities deliberately have no FK to live hosts/clusters/templates.
-- Deleting or recreating a resource must preserve its historical conversations.
CREATE TABLE resource_ai_agent (
    id varchar(64) NOT NULL,
    resource_type varchar(16) NOT NULL,
    resource_id varchar(64) NOT NULL,
    resource_generation bigint NOT NULL,
    display_name varchar(128) NOT NULL,
    template_key varchar(50) NOT NULL,
    archived boolean NOT NULL DEFAULT false,
    created_at datetime(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_resource_ai_identity UNIQUE (resource_type, resource_id, resource_generation),
    CONSTRAINT ck_resource_ai_generation CHECK (
        (resource_type = 'HOST' AND resource_generation > 0) OR
        (resource_type = 'CLUSTER' AND resource_generation = 0)
    )
) ENGINE=InnoDB;

-- Existing sessions remain ordinary sessions. Never infer a binding from prompts/names.
ALTER TABLE ai_chat_session ADD COLUMN resource_agent_id varchar(64) NULL;
CREATE INDEX idx_ai_chat_session_resource ON ai_chat_session (resource_agent_id);
ALTER TABLE ai_chat_session ADD CONSTRAINT fk_ai_chat_session_resource
    FOREIGN KEY (resource_agent_id) REFERENCES resource_ai_agent(id) ON DELETE RESTRICT ON UPDATE RESTRICT;
