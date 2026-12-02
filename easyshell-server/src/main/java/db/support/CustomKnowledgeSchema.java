package db.support;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;

/** Final-schema-chain DDL for owner-scoped custom knowledge bases. */
public final class CustomKnowledgeSchema {
    private CustomKnowledgeSchema() { }

    private static final List<String> STATEMENTS = List.of(
            "CREATE TABLE ai_knowledge_base ("
                    + "id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + "scope VARCHAR(16) NOT NULL,"
                    + "owner_user_id BIGINT NULL,"
                    + "name VARCHAR(128) NOT NULL,"
                    + "description VARCHAR(1000) NULL,"
                    + "enabled TINYINT NOT NULL DEFAULT 1,"
                    + "version BIGINT NOT NULL DEFAULT 0,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6))",
            "CREATE INDEX idx_ai_knowledge_base_owner ON ai_knowledge_base(owner_user_id,scope)",
            "CREATE TABLE ai_knowledge_entry ("
                    + "id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + "knowledge_base_id VARCHAR(64) NOT NULL,"
                    + "title VARCHAR(255) NOT NULL,"
                    + "when_to_use VARCHAR(1000) NULL,"
                    + "content MEDIUMTEXT NOT NULL,"
                    + "enabled TINYINT NOT NULL DEFAULT 1,"
                    + "sort_order INT NOT NULL DEFAULT 0,"
                    + "version BIGINT NOT NULL DEFAULT 0,"
                    + "created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                    + "CONSTRAINT fk_ai_knowledge_entry_base FOREIGN KEY(knowledge_base_id) "
                    + "REFERENCES ai_knowledge_base(id) ON DELETE CASCADE)",
            "CREATE INDEX idx_ai_knowledge_entry_base ON ai_knowledge_entry(knowledge_base_id,sort_order,id)",
            "CREATE TABLE ai_knowledge_base_agent ("
                    + "knowledge_base_id VARCHAR(64) NOT NULL,"
                    + "agent_key VARCHAR(64) NOT NULL,"
                    + "PRIMARY KEY(knowledge_base_id,agent_key),"
                    + "CONSTRAINT fk_ai_knowledge_base_agent_base FOREIGN KEY(knowledge_base_id) "
                    + "REFERENCES ai_knowledge_base(id) ON DELETE CASCADE)"
    );

    public static int checksum() {
        CRC32 crc = new CRC32();
        for (String statement : STATEMENTS) {
            crc.update(statement.getBytes(StandardCharsets.UTF_8));
        }
        return (int) crc.getValue();
    }

    public static void install(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            for (String sql : STATEMENTS) statement.execute(sql);
        }
    }
}
