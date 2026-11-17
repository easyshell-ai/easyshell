package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Shared project notes/plans/todos and per-session pins, with optimistic versions. */
public final class ProjectKnowledgeSchema {
    private ProjectKnowledgeSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_project_knowledge ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "workspace_cluster_id BIGINT NOT NULL DEFAULT 0,"
                    + "kind VARCHAR(16) NOT NULL,"
                    + "title VARCHAR(200) NOT NULL,"
                    + "body TEXT NULL,"
                    + "parent_plan_id VARCHAR(64) NULL,"
                    + "completed BOOLEAN NOT NULL DEFAULT FALSE,"
                    + "depends_on_json VARCHAR(2000) NULL,"
                    + "origin_session_id VARCHAR(64) NULL,"
                    + "linked_session_id VARCHAR(64) NULL,"
                    + "version BIGINT NOT NULL DEFAULT 1,"
                    + "created_by BIGINT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_project_knowledge_kind CHECK (kind IN ('NOTE','PLAN','TODO')))",
            "CREATE INDEX idx_project_knowledge_scope ON ai_project_knowledge(workspace_cluster_id, kind, updated_at)",
            "CREATE INDEX idx_project_knowledge_plan ON ai_project_knowledge(parent_plan_id)",
            "CREATE TABLE ai_session_knowledge_pin ("
                    + "user_id BIGINT NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "knowledge_id VARCHAR(64) NOT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(user_id, session_id, knowledge_id))",
            "CREATE INDEX idx_session_knowledge_pin_session ON ai_session_knowledge_pin(session_id, user_id)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported project knowledge database");
        }
        try (var statement = connection.createStatement()) {
            for (String sql : DDL) statement.execute(sql);
        }
    }

    public static int checksum() {
        var crc = new java.util.zip.CRC32();
        crc.update(String.join("\n", DDL).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return (int) crc.getValue();
    }
}
