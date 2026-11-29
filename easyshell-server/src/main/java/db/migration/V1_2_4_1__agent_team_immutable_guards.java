package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Dialect-specific database enforcement; discovered by Flyway's default db/migration scan. */
public class V1_2_4_1__agent_team_immutable_guards extends BaseJavaMigration {
    private static final Map<String, List<String>> IMMUTABLE = Map.of(
        "ai_chat_session", List.of("id", "resource_agent_id"),
        "ai_team_identity", List.of("id", "kind", "registration_key", "resource_agent_id", "created_at"),
        "ai_team_participant", List.of("id", "session_id", "kind", "user_id", "agent_identity_id", "agent_identity_kind", "resource_agent_id", "template_ref", "joined_at", "display_name_snapshot"),
        "ai_team_topic", List.of("id", "session_id", "created_at"),
        "ai_team_message_mention", List.of("session_id", "message_id", "participant_id", "purpose", "ordinal"),
        "ai_team_reception_operation", List.of("id", "session_id", "requester_user_id", "operation_type", "idempotency_key_digest", "lookup_digest_version", "request_digest", "request_digest_version", "created_at", "idempotency_expires_at", "apply_deadline_at"),
        "ai_team_event", List.of("id", "session_id", "seq", "schema_version", "type", "topic_id", "actor_kind", "actor_user_id", "actor_participant_id", "actor_agent_identity_id", "actor_producer", "actor_display_name_snapshot", "payload_json", "occurred_at"),
        "ai_chat_message", List.of("id", "session_id", "message_seq", "topic_id", "kind", "reply_to_message_id", "initiator_user_id", "payload_schema_version", "payload_json", "sender_kind", "sender_user_id", "sender_participant_id", "sender_agent_identity_id", "sender_producer", "sender_display_name_snapshot", "provenance_type", "reception_operation_id", "source_event_id", "legacy_message_id")
    );
    private static final List<String> MESSAGE_BODY = List.of("role", "content", "tool_call_id", "tool_name", "process_data", "created_at");

    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        String product = c.getMetaData().getDatabaseProductName();
        if ("H2".equals(product)) {
            for (String table : IMMUTABLE.keySet()) {
                String source = "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { "
                    + "public void fire(java.sql.Connection c, Object[] o, Object[] n) throws java.sql.SQLException { "
                    + V1_2_4_1__agent_team_immutable_guards.class.getName() + ".check(c,\"" + table + "\",o,n); } }; }";
                execute(c, "CREATE TRIGGER trg_team_" + table + " BEFORE "
                    + (table.equals("ai_chat_message") ? "INSERT, UPDATE" : "UPDATE")
                    + " ON " + table + " FOR EACH ROW AS '" + source.replace("'", "''") + "'");
            }
        } else if ("MySQL".equals(product)) {
            int major = c.getMetaData().getDatabaseMajorVersion();
            int minor = c.getMetaData().getDatabaseMinorVersion();
            String version = c.getMetaData().getDatabaseProductVersion();
            if (major < 8 || (major == 8 && minor == 0 && patchVersion(version) < 16)) {
                throw new SQLException("P3a requires MySQL 8.0.16+ with enforced CHECK constraints");
            }
            for (String statement : mysqlStatements()) execute(c, statement);
        } else {
            throw new SQLException("Unsupported team integrity dialect: " + product);
        }
    }

    private static int patchVersion(String version) {
        String[] pieces = version.split("[.\\-]");
        return pieces.length > 2 ? Integer.parseInt(pieces[2]) : 0;
    }

    /** Kept public so syntax/contract tests exercise exactly the production statements. */
    public static List<String> mysqlStatements() {
        List<String> statements = new ArrayList<>();
        IMMUTABLE.forEach((table, columns) -> {
            String changed = String.join(" OR ", columns.stream().map(V1_2_4_1__agent_team_immutable_guards::mysqlChanged).toList());
            String fence = "";
            if (table.equals("ai_chat_message")) {
                String bodyChanged = String.join(" OR ", MESSAGE_BODY.stream().map(V1_2_4_1__agent_team_immutable_guards::mysqlChanged).toList());
                changed += " OR (OLD.provenance_type IS NOT NULL AND (" + bodyChanged + "))";
                fence = "IF OLD.provenance_type IS NULL THEN " + mysqlMessageFence("OLD", true) + " END IF; ";
            }
            statements.add("CREATE TRIGGER trg_team_" + table + " BEFORE UPDATE ON " + table
                + " FOR EACH ROW BEGIN " + fence + "IF " + changed + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TEAM_IMMUTABLE'; END IF; END");
        });
        statements.add("CREATE TRIGGER trg_team_message_insert BEFORE INSERT ON ai_chat_message FOR EACH ROW BEGIN "
            + "IF NEW.provenance_type = 'LEGACY_UNATTRIBUTED' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='CONVERSION_UNAVAILABLE'; END IF; "
            + mysqlMessageFence("NEW", false) + "END");
        return List.copyOf(statements);
    }

    private static String mysqlChanged(String column) {
        // Both operands are the same declared column type, serialized by MySQL identically.
        // BINARY casts avoid collation folding and PAD SPACE equality, including TEXT payloads.
        return "NOT (CAST(OLD." + column + " AS BINARY) <=> CAST(NEW." + column + " AS BINARY))";
    }

    private static String mysqlMessageFence(String row, boolean legacyUpdate) {
        // Plain reads only: writers acquire session -> message locks before invoking this trigger.
        return "IF EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id=" + row + ".session_id AND s.archived_at IS NOT NULL) "
            + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='SESSION_ARCHIVED'; END IF; "
            + "IF " + (legacyUpdate ? "" : row + ".provenance_type IS NULL AND ")
            + "EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id=" + row + ".session_id AND (s.mode='GROUP' OR s.team_schema_version IS NOT NULL OR s.team_enabled_at IS NOT NULL)) "
            + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TEAM_PROVENANCE_REQUIRED'; END IF; ";
    }

    /** H2's runtime-compiled Trigger delegates here; no H2 dependency in production code. */
    public static void check(Connection c, String table, Object[] oldRow, Object[] newRow) throws SQLException {
        Map<String, Integer> indices = new HashMap<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) indices.put(md.getColumnName(i).toLowerCase(Locale.ROOT), i - 1);
        }
        if (oldRow == null) {
            Object provenance = newRow[indices.get("provenance_type")];
            if ("LEGACY_UNATTRIBUTED".equals(provenance)) throw violation("CONVERSION_UNAVAILABLE");
            checkMessageFence(c, newRow[indices.get("session_id")], provenance == null);
            return;
        }
        if (table.equals("ai_chat_message") && oldRow[indices.get("provenance_type")] == null) {
            checkMessageFence(c, oldRow[indices.get("session_id")], true);
        }
        List<String> columns = new ArrayList<>(IMMUTABLE.get(table));
        if (table.equals("ai_chat_message") && oldRow[indices.get("provenance_type")] != null) columns.addAll(MESSAGE_BODY);
        for (String col : columns) {
            int i = indices.get(col);
            if (!Objects.deepEquals(oldRow[i], newRow[i])) throw violation("TEAM_IMMUTABLE");
        }
    }

    private static void checkMessageFence(Connection c, Object sessionId, boolean legacy) throws SQLException {
        try (PreparedStatement p = c.prepareStatement("SELECT archived_at,mode,team_schema_version,team_enabled_at FROM ai_chat_session WHERE id=?")) {
            p.setObject(1, sessionId);
            try (ResultSet rs = p.executeQuery()) {
                if (!rs.next()) return; // Historical orphan rows remain compatible.
                if (rs.getObject(1) != null) throw violation("SESSION_ARCHIVED");
                if (legacy && ("GROUP".equals(rs.getString(2)) || rs.getObject(3) != null || rs.getObject(4) != null)) {
                    throw violation("TEAM_PROVENANCE_REQUIRED");
                }
            }
        }
    }

    private static SQLException violation(String reason) { return new SQLException(reason, "45000"); }
    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement statement = c.createStatement()) { statement.execute(sql); }
    }
}
