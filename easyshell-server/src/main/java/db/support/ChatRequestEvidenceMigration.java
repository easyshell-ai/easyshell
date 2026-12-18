package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

/** Request content follows the session lifetime; usage observations survive session removal. */
public abstract class ChatRequestEvidenceMigration extends BaseJavaMigration {
    private static final String TABLE = """
            CREATE TABLE IF NOT EXISTS ai_chat_request_evidence (
                invocation_id VARCHAR(128) NOT NULL PRIMARY KEY,
                session_id VARCHAR(64) NOT NULL,
                actor_id BIGINT NOT NULL,
                run_id VARCHAR(64) NOT NULL,
                turn_id VARCHAR(64) NOT NULL,
                attempt_no INT NOT NULL,
                iteration_no INT NOT NULL,
                retry_no INT NOT NULL,
                snapshot_json MEDIUMTEXT NOT NULL,
                snapshot_sha256 CHAR(64) NOT NULL,
                response_received BOOLEAN NOT NULL DEFAULT FALSE,
                CONSTRAINT ck_chat_request_position CHECK (attempt_no > 0 AND iteration_no > 0 AND retry_no IN (0,1)),
                INDEX idx_chat_request_turn (session_id,turn_id,attempt_no,iteration_no,retry_no),
                CONSTRAINT fk_chat_request_usage FOREIGN KEY (invocation_id) REFERENCES ai_chat_actual_usage(invocation_id),
                CONSTRAINT fk_chat_request_session FOREIGN KEY (session_id) REFERENCES ai_chat_session(id) ON DELETE CASCADE
            ) ENGINE=InnoDB
            """;

    // H2 fires child delete triggers on a cascade. MySQL skips them.
    private static final String H2_GUARD = """
            CREATE TRIGGER trg_chat_request BEFORE INSERT, UPDATE, DELETE ON ai_chat_request_evidence FOR EACH ROW AS '
            org.h2.api.Trigger create() {
                return new org.h2.tools.TriggerAdapter() {
                    public void fire(java.sql.Connection c, java.sql.ResultSet before, java.sql.ResultSet after)
                            throws java.sql.SQLException {
                        if (after == null) {
                            try (java.sql.PreparedStatement p = c.prepareStatement("SELECT 1 FROM ai_chat_session WHERE id=?")) {
                                p.setString(1, before.getString("session_id"));
                                try (java.sql.ResultSet rows = p.executeQuery()) {
                                    if (!rows.next()) return;
                                }
                            }
                        } else if (before == null) {
                            if (!after.getBoolean("response_received")) return;
                        } else if (!before.getBoolean("response_received") && after.getBoolean("response_received")) {
                            java.sql.ResultSetMetaData columns = before.getMetaData();
                            for (int i = 1; i <= columns.getColumnCount(); i++) {
                                if (!"response_received".equalsIgnoreCase(columns.getColumnName(i))
                                        && !java.util.Objects.equals(before.getString(i), after.getString(i))) {
                                    throw new java.sql.SQLException("CHAT_REQUEST_IMMUTABLE", "45000");
                                }
                            }
                            return;
                        }
                        throw new java.sql.SQLException("CHAT_REQUEST_IMMUTABLE", "45000");
                    }
                };
            }'
            """;
    private static final String MYSQL_INSERT = """
            CREATE TRIGGER trg_chat_request_insert BEFORE INSERT ON ai_chat_request_evidence FOR EACH ROW
            BEGIN
                IF NEW.response_received <> 0 THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CHAT_REQUEST_IMMUTABLE';
                END IF;
            END
            """;
    private static final String MYSQL_UPDATE = """
            CREATE TRIGGER trg_chat_request_update BEFORE UPDATE ON ai_chat_request_evidence FOR EACH ROW
            BEGIN
                IF OLD.response_received <> 0 OR NEW.response_received <> 1
                    OR CAST(OLD.invocation_id AS BINARY) <> CAST(NEW.invocation_id AS BINARY)
                    OR CAST(OLD.session_id AS BINARY) <> CAST(NEW.session_id AS BINARY)
                    OR OLD.actor_id <> NEW.actor_id
                    OR CAST(OLD.run_id AS BINARY) <> CAST(NEW.run_id AS BINARY)
                    OR CAST(OLD.turn_id AS BINARY) <> CAST(NEW.turn_id AS BINARY)
                    OR OLD.attempt_no <> NEW.attempt_no OR OLD.iteration_no <> NEW.iteration_no
                    OR OLD.retry_no <> NEW.retry_no
                    OR CAST(OLD.snapshot_sha256 AS BINARY) <> CAST(NEW.snapshot_sha256 AS BINARY)
                    OR CAST(OLD.snapshot_json AS BINARY) <> CAST(NEW.snapshot_json AS BINARY) THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CHAT_REQUEST_IMMUTABLE';
                END IF;
            END
            """;
    private static final String MYSQL_DELETE = """
            CREATE TRIGGER trg_chat_request_delete BEFORE DELETE ON ai_chat_request_evidence FOR EACH ROW
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CHAT_REQUEST_IMMUTABLE'
            """;

    @Override
    public final Integer getChecksum() {
        var crc = new CRC32();
        for (String ddl : List.of(TABLE, H2_GUARD, MYSQL_INSERT, MYSQL_UPDATE, MYSQL_DELETE)) {
            crc.update(ddl.getBytes(StandardCharsets.UTF_8));
        }
        return (int) crc.getValue();
    }

    @Override
    public final void migrate(Context context) throws SQLException {
        var connection = context.getConnection();
        boolean h2 = switch (connection.getMetaData().getDatabaseProductName()) {
            case "H2" -> true;
            case "MySQL" -> false;
            default -> throw new SQLException("CHAT_REQUEST_DIALECT", "45000");
        };
        try (var statement = connection.createStatement()) {
            statement.execute(TABLE);
            // Resume independently committed DDL without dropping live guards.
            var installed = guardedEvents(connection);
            if (h2) {
                if (installed.isEmpty()) statement.execute(H2_GUARD);
            } else {
                if (!installed.contains("insert")) statement.execute(MYSQL_INSERT);
                if (!installed.contains("update")) statement.execute(MYSQL_UPDATE);
                if (!installed.contains("delete")) statement.execute(MYSQL_DELETE);
            }
        }
    }

    static Set<String> guardedEvents(Connection connection) throws SQLException {
        boolean h2 = "H2".equals(connection.getMetaData().getDatabaseProductName());
        var installed = new HashSet<String>();
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT LOWER(trigger_name), LOWER(event_manipulation) FROM information_schema.triggers
                WHERE trigger_schema=SCHEMA() AND LOWER(event_object_table)='ai_chat_request_evidence'
                    AND action_timing='BEFORE' AND action_orientation='ROW'
                """)) {
            while (rows.next()) {
                String event = rows.getString(2);
                if (rows.getString(1).equals(h2 ? "trg_chat_request" : "trg_chat_request_" + event)) installed.add(event);
            }
        }
        return installed;
    }
}
