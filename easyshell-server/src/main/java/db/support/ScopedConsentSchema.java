package db.support;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** External lookups and reusable repairs have independent consent, separate from shell policy. */
public final class ScopedConsentSchema {
    private ScopedConsentSchema() { }

    public static List<String> ddl() {
        return List.of("""
                CREATE TABLE ai_mcp_session_consent (
                    session_id VARCHAR(64) NOT NULL,
                    actor_id BIGINT NOT NULL,
                    version BIGINT NOT NULL,
                    consent_id VARCHAR(36) NULL UNIQUE,
                    updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                    PRIMARY KEY (session_id,actor_id),
                    CONSTRAINT ck_mcp_consent_version CHECK (version > 0),
                    CONSTRAINT fk_mcp_consent_actor FOREIGN KEY (actor_id)
                        REFERENCES sys_user(id) ON DELETE CASCADE,
                    CONSTRAINT fk_mcp_consent_session FOREIGN KEY (session_id)
                        REFERENCES ai_chat_session(id) ON DELETE CASCADE
                )
                """, """
                CREATE TABLE ai_ops_repair_consent_cutover (
                    id INT NOT NULL PRIMARY KEY,
                    last_legacy_id BIGINT NOT NULL,
                    CONSTRAINT ck_repair_cutover_singleton CHECK (id = 1)
                )
                """);
    }

    /** Freeze the auto-increment boundary once, including pending grants awaiting a late receipt.
     * Historical decisions and account MCP preferences remain evidence, never scoped consent. */
    public static void retireLegacy(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            try (var existing = statement.executeQuery("SELECT id FROM ai_ops_repair_consent_cutover WHERE id=1")) {
                if (existing.next()) return;
            }
            statement.executeUpdate("""
                    INSERT INTO ai_ops_repair_consent_cutover(id,last_legacy_id)
                    SELECT 1,COALESCE(MAX(id),0) FROM ai_ops_repair_authorization
                    """);
        }
    }
}
