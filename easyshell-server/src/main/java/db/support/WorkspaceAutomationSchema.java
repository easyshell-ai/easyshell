package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Goal state, manual result review and read-only multi-model comparison facts. */
public final class WorkspaceAutomationSchema {
    private WorkspaceAutomationSchema() { }

    public static final List<String> DDL = List.of(
            "CREATE TABLE ai_session_goal ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "objective TEXT NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "reason VARCHAR(500) NULL,"
                    + "version BIGINT NOT NULL DEFAULT 1,"
                    + "last_audited_run_id VARCHAR(64) NULL,"
                    + "auto_continue BOOLEAN NOT NULL DEFAULT FALSE,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_session_goal UNIQUE(session_id),"
                    + "CONSTRAINT ck_session_goal_state CHECK (state IN ('ACTIVE','PAUSED','COMPLETED','BLOCKED')))",
            "CREATE INDEX idx_session_goal_state ON ai_session_goal(state, updated_at)",
            "CREATE TABLE ai_chat_review ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "manifest_hash VARCHAR(64) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "note VARCHAR(2000) NULL,"
                    + "reviewer BIGINT NOT NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_chat_review_session UNIQUE(session_id),"
                    + "CONSTRAINT ck_chat_review_state CHECK (state IN ('ACCEPTED','NEEDS_ACTION')))",
            "CREATE TABLE ai_multirun_group ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "user_id BIGINT NOT NULL,"
                    + "message TEXT NOT NULL,"
                    + "execution_mode VARCHAR(16) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "fusion_session_id VARCHAR(64) NULL,"
                    + "fusion_run_id VARCHAR(64) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT ck_multirun_state CHECK (state IN ('RUNNING','PARTIAL','READY','FUSING','FUSED','STOPPED')))",
            "CREATE INDEX idx_multirun_group_user ON ai_multirun_group(user_id, created_at)",
            "CREATE TABLE ai_multirun_lane ("
                    + "id VARCHAR(64) NOT NULL,"
                    + "group_id VARCHAR(64) NOT NULL,"
                    + "lane_index INT NOT NULL,"
                    + "provider VARCHAR(128) NULL,"
                    + "model VARCHAR(256) NULL,"
                    + "agent_key VARCHAR(32) NULL,"
                    + "session_id VARCHAR(64) NOT NULL,"
                    + "run_id VARCHAR(64) NOT NULL,"
                    + "state VARCHAR(16) NOT NULL,"
                    + "error VARCHAR(500) NULL,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "PRIMARY KEY(id),"
                    + "CONSTRAINT uk_multirun_lane UNIQUE(group_id, lane_index))",
            "CREATE INDEX idx_multirun_lane_group ON ai_multirun_lane(group_id, lane_index)"
    );

    public static void install(Connection connection) throws SQLException {
        String dialect = connection.getMetaData().getDatabaseProductName();
        if (!"MySQL".equalsIgnoreCase(dialect) && !"H2".equalsIgnoreCase(dialect)) {
            throw new SQLException("Unsupported workspace automation database");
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
