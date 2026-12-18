package db.support;

import java.util.List;

/** Shared by the standard and legacy migration chains. No queries or remote documents are stored. */
public final class ExternalKnowledgeSchema {
    private ExternalKnowledgeSchema() { }

    public static List<String> ddl() {
        return List.of("""
                CREATE TABLE ai_knowledge_connector (
                    id VARCHAR(32) NOT NULL PRIMARY KEY,
                    owner_user_id BIGINT NOT NULL,
                    version BIGINT NOT NULL,
                    name VARCHAR(80) NOT NULL,
                    description VARCHAR(500) NOT NULL,
                    connector_type VARCHAR(16) NOT NULL,
                    endpoint VARCHAR(2048) NOT NULL,
                    dataset_id VARCHAR(256) NULL,
                    auth_mode VARCHAR(16) NOT NULL,
                    sealed_secret MEDIUMTEXT NULL,
                    mapping_json MEDIUMTEXT NULL,
                    shared_dataset TINYINT NOT NULL DEFAULT 0,
                    model_use TINYINT NOT NULL DEFAULT 0,
                    enabled TINYINT NOT NULL DEFAULT 0,
                    automatic TINYINT NOT NULL DEFAULT 0,
                    allowed_terms VARCHAR(1024) NOT NULL DEFAULT '',
                    probe_sequence BIGINT NOT NULL DEFAULT 0,
                    trial_passed TINYINT NOT NULL DEFAULT 0,
                    last_trial_at TIMESTAMP(6) NULL,
                    latency_ms BIGINT NULL,
                    failure VARCHAR(64) NULL,
                    consecutive_failures INT NOT NULL DEFAULT 0,
                    retry_after_ms BIGINT NOT NULL DEFAULT 0,
                    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                )
                """,
                "CREATE INDEX idx_knowledge_connector_owner ON ai_knowledge_connector(owner_user_id,id)",
                "CREATE INDEX idx_knowledge_connector_enabled ON ai_knowledge_connector(enabled,id)");
    }
}
