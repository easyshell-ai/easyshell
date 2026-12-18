package db.support;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    private static final String EVIDENCE = "ai_chat_request_evidence";
    private static final String GUARD = "trg_chat_request";
    private static final List<String> EVENTS = List.of("insert", "update", "delete");
    private static final Map<String, String> MYSQL_GUARDS = Map.of(
            "insert", MYSQL_INSERT, "update", MYSQL_UPDATE, "delete", MYSQL_DELETE);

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
        install(context.getConnection());
    }

    static void install(Connection connection) throws SQLException {
        boolean h2 = isH2(connection);
        try (var statement = connection.createStatement()) {
            statement.execute(TABLE);
            // MySQL can commit each DDL independently. Validate every survivor before adding any missing guard.
            var failures = new ArrayList<String>();
            var installed = inspect(connection, h2, failures);
            if (!failures.isEmpty()) throw conflict(failures);
            if (installed.containsAll(EVENTS)) return;
            if (h2) {
                statement.execute(H2_GUARD);
            } else {
                for (String event : EVENTS) {
                    if (!installed.contains(event)) statement.execute(MYSQL_GUARDS.get(event));
                }
            }
            verify(connection, failures);
            if (!failures.isEmpty()) throw conflict(failures);
        }
    }

    private static SQLException conflict(List<String> failures) {
        return new SQLException("CHAT_REQUEST_SCHEMA:" + String.join(",", failures), "45000");
    }

    private static boolean isH2(Connection connection) throws SQLException {
        return switch (connection.getMetaData().getDatabaseProductName()) {
            case "H2" -> true;
            case "MySQL" -> false;
            default -> throw new SQLException("CHAT_REQUEST_DIALECT", "45000");
        };
    }

    static void verify(Connection connection, List<String> failures) throws SQLException {
        var installed = inspect(connection, isH2(connection), failures);
        for (String event : EVENTS) {
            if (!installed.contains(event)) failures.add("MISSING_TRIGGER:" + EVIDENCE + "." + event);
        }
    }

    private static Set<String> inspect(Connection connection, boolean h2, List<String> failures) throws SQLException {
        boolean upper = h2 && connection.getMetaData().storesUpperCaseIdentifiers();
        String table = upper ? EVIDENCE.toUpperCase(Locale.ROOT) : EVIDENCE;
        String guard = upper ? GUARD.toUpperCase(Locale.ROOT) : GUARD;
        checkPosition(connection, h2, upper, table, failures);
        var installed = new HashSet<String>();
        // Include collisions on other tables and unexpected triggers that could rewrite NEW after our guard.
        String query = """
                SELECT trigger_name, LOWER(event_manipulation), event_object_table, action_timing, action_orientation, %s
                FROM information_schema.triggers WHERE trigger_schema=SCHEMA() AND (
                    LOWER(event_object_table)='ai_chat_request_evidence' OR LOWER(trigger_name) IN
                    ('trg_chat_request','trg_chat_request_insert','trg_chat_request_update','trg_chat_request_delete'))
                """.formatted(h2 ? "java_class" : "action_statement");
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            while (rows.next()) {
                String event = rows.getString(2);
                String name = h2 ? guard : guard + "_" + event;
                boolean valid = EVENTS.contains(event) && name.equals(rows.getString(1)) && table.equals(rows.getString(3))
                        && "BEFORE".equals(rows.getString(4)) && "ROW".equals(rows.getString(5))
                        && (h2 ? rows.getString(6) == null : matchesMySqlBody(event, rows.getString(6)));
                if (!valid || !installed.add(event)) {
                    failures.add("INVALID_TRIGGER:" + EVIDENCE + "." + event);
                }
            }
        }
        if (h2 && !installed.isEmpty() && (!installed.containsAll(EVENTS) || !matchesH2Source(connection, guard, table))) {
            failures.add("INVALID_TRIGGER:" + EVIDENCE + "." + GUARD);
            return Set.of();
        }
        return installed;
    }

    private static boolean matchesMySqlBody(String event, String body) {
        String ddl = MYSQL_GUARDS.get(event);
        // These fixed bodies contain no whitespace inside literals. Preserve every operator and token boundary.
        String expected = ddl.substring(ddl.indexOf('\n') + 1).strip().replaceAll("\\s+", " ");
        return body != null && expected.equals(body.strip().replaceAll("\\s+", " "));
    }

    private static boolean matchesH2Source(Connection connection, String guard, String table) throws SQLException {
        // H2 omits inline AS source from INFORMATION_SCHEMA. Read only this table's DDL and never log it.
        String schema = "\"" + connection.getSchema().replace("\"", "\"\"") + "\".";
        // H2 2.3 renders this multiline ASCII literal as U&'...' with escaped line feeds.
        String literal = H2_GUARD.substring(H2_GUARD.indexOf('\'')).stripTrailing().replace("\n", "\\000a");
        String expected = "CREATE FORCE TRIGGER " + schema + "\"" + guard + "\" BEFORE INSERT, UPDATE, DELETE ON "
                + schema + "\"" + table + "\" FOR EACH ROW QUEUE 1024 AS U&" + literal + ";";
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SCRIPT NODATA NOPASSWORDS NOSETTINGS TABLE ai_chat_request_evidence
                """)) {
            while (rows.next()) if (expected.equals(rows.getString(1))) return true;
            return false;
        }
    }

    private static void checkPosition(Connection connection, boolean h2, boolean upper, String table,
                                      List<String> failures) throws SQLException {
        // These are the engines' canonical renderings of the committed CHECK. H2 orders IN before comparisons.
        String expected = h2 ? "(\"retry_no\" IN(0, 1)) AND (\"attempt_no\" > 0) AND (\"iteration_no\" > 0)"
                : "((`attempt_no` > 0) and (`iteration_no` > 0) and (`retry_no` in (0,1)))";
        if (upper) expected = expected.toUpperCase(Locale.ROOT);
        String key = EVIDENCE + ".ck_chat_request_position";
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT t.table_name, t.enforced, c.check_clause FROM information_schema.table_constraints t
                JOIN information_schema.check_constraints c
                  ON c.constraint_schema=t.constraint_schema AND c.constraint_name=t.constraint_name
                WHERE t.table_schema=SCHEMA() AND t.constraint_schema=SCHEMA() AND t.constraint_type='CHECK'
                    AND LOWER(t.table_name)='ai_chat_request_evidence' AND LOWER(t.constraint_name)='ck_chat_request_position'
                """)) {
            if (!rows.next()) {
                failures.add("MISSING_CHECK:" + key);
            } else if (!table.equals(rows.getString(1)) || !"YES".equals(rows.getString(2)) || rows.getString(3) == null
                    || !expected.equals(rows.getString(3).replaceAll("\\s+", " ")) || rows.next()) {
                failures.add("INVALID_CHECK:" + key);
            }
        }
    }
}
