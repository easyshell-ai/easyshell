-- Custom knowledge bases. System bases are read-only and seeded by the application;
-- user bases are owned by one account and optionally restricted to selected Agent keys.
CREATE TABLE ai_knowledge_base (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    scope VARCHAR(16) NOT NULL,
    owner_user_id BIGINT NULL,
    name VARCHAR(128) NOT NULL,
    description VARCHAR(1000) NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_ai_knowledge_base_owner (owner_user_id, scope),
    CONSTRAINT chk_ai_knowledge_base_scope CHECK (scope IN ('SYSTEM','USER'))
) ENGINE=InnoDB;

CREATE TABLE ai_knowledge_entry (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    title VARCHAR(255) NOT NULL,
    when_to_use VARCHAR(1000) NULL,
    content MEDIUMTEXT NOT NULL,
    enabled TINYINT NOT NULL DEFAULT 1,
    sort_order INT NOT NULL DEFAULT 0,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_ai_knowledge_entry_base (knowledge_base_id, sort_order, id),
    CONSTRAINT fk_ai_knowledge_entry_base FOREIGN KEY (knowledge_base_id)
        REFERENCES ai_knowledge_base(id) ON DELETE CASCADE
) ENGINE=InnoDB;

CREATE TABLE ai_knowledge_base_agent (
    knowledge_base_id VARCHAR(64) NOT NULL,
    agent_key VARCHAR(64) NOT NULL,
    PRIMARY KEY (knowledge_base_id, agent_key),
    CONSTRAINT fk_ai_knowledge_base_agent_base FOREIGN KEY (knowledge_base_id)
        REFERENCES ai_knowledge_base(id) ON DELETE CASCADE
) ENGINE=InnoDB;
