package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Retires the legacy group protocol in place; never rewrites Flyway history or dispatch evidence. */
public final class V1_2_30__retire_legacy_team extends BaseJavaMigration {
    public static final Set<String> TABLES = Set.of(
            "ai_team_identity", "ai_team_participant", "ai_team_topic", "ai_team_reception_operation",
            "ai_team_event", "ai_team_message_mention", "ai_team_work_item", "ai_team_run", "ai_team_call",
            "ai_team_model_input", "ai_team_credential_metadata", "ai_team_routing_plan", "ai_team_routing_target",
            "ai_team_tool_policy", "ai_team_tool_call", "ai_team_tool_budget", "ai_team_tool_work_usage",
            "ai_team_tool_model_usage", "ai_team_model_budget", "ai_team_delegation", "ai_team_model_slot",
            "ai_team_model_charge", "ai_team_tool_provision_ref", "ai_team_tool_reconciliation");
    public static final Map<String, Set<String>> COLUMNS = Map.of(
            "ai_chat_session", Set.of("mode", "coordinator_participant_id", "revision", "last_message_seq",
                    "last_event_seq", "team_schema_version", "team_enabled_at", "runtime_mode"),
            "ai_chat_message", Set.of("message_seq", "topic_id", "kind", "reply_to_message_id", "initiator_user_id",
                    "payload_schema_version", "payload_json", "sender_kind", "sender_user_id", "sender_participant_id",
                    "sender_agent_identity_id", "sender_producer", "sender_display_name_snapshot", "provenance_type",
                    "reception_operation_id", "source_event_id", "legacy_message_id", "work_item_id", "run_id",
                    "call_id", "consultation_call_id"));

    @Override public void migrate(Context context) throws Exception { retire(context.getConnection()); }

    public static void retire(Connection c) throws SQLException {
        String product = c.getMetaData().getDatabaseProductName();
        boolean h2 = product.equalsIgnoreCase("H2");
        if (!h2 && !product.equalsIgnoreCase("MySQL")) throw new SQLException("Unsupported retirement dialect");
        String schema = c.getSchema();
        if (!h2) schema = c.getCatalog();
        // JDBC metadata requires the database's exact identifier spelling. Keep it
        // alongside normalized policy names (H2 defaults to uppercase identifiers).
        var physicalTables = new TreeMap<String, String>();
        try (var p = c.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_schema=?")) {
            p.setString(1, schema);
            try (var r = p.executeQuery()) {
                while (r.next()) physicalTables.put(r.getString(1).toLowerCase(Locale.ROOT), r.getString(1));
            }
        }
        var present = physicalTables.keySet();
        for (String table : present)
            if (table.startsWith("ai_team_") && !TABLES.contains(table))
                throw new SQLException("Unrecognized legacy team table; retirement requires explicit review: " + table);

        boolean hasMode = names(c, "SELECT column_name FROM information_schema.columns WHERE table_schema=? AND LOWER(table_name)='ai_chat_session'", schema).contains("mode");
        if (hasMode) {
            // A group must not contain formal primary/child sessions or durable chat execution.
            // Reject such unexpected mixtures before MySQL's nontransactional DDL starts.
            for (String table : Set.of("ai_chat_attachment", "ai_chat_run_snapshot", "ai_chat_actual_usage",
                    "ai_chat_submission")) {
                if (!present.contains(table)) continue;
                try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM " + quote(table)
                        + " x JOIN ai_chat_session s ON s.id=x.session_id WHERE s.mode='GROUP'")) {
                    r.next(); if (r.getLong(1) != 0) throw new SQLException("Group session owns formal chat records: " + table);
                }
            }
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM ai_chat_session child JOIN ai_chat_session parent ON parent.id=child.parent_session_id WHERE parent.mode='GROUP'")) {
                r.next(); if (r.getLong(1) != 0) throw new SQLException("Group session has formal child sessions");
            }
        }

        // Preflight every inbound FK before any DDL. Formal resources must never be cascade-deleted.
        record ForeignKey(String table, String name) {}
        var keys = new ArrayList<ForeignKey>();
        for (String table : present) {
            try (var rs = c.getMetaData().getImportedKeys(c.getCatalog(), h2 ? schema : null, physicalTables.get(table))) {
                while (rs.next()) {
                    String source = rs.getString("FKTABLE_NAME").toLowerCase(Locale.ROOT);
                    String target = rs.getString("PKTABLE_NAME").toLowerCase(Locale.ROOT);
                    String column = rs.getString("FKCOLUMN_NAME").toLowerCase(Locale.ROOT);
                    String targetColumn = rs.getString("PKCOLUMN_NAME").toLowerCase(Locale.ROOT);
                    if (!TABLES.contains(source) && !TABLES.contains(target)
                            && !COLUMNS.getOrDefault(source, Set.of()).contains(column)
                            && !COLUMNS.getOrDefault(target, Set.of()).contains(targetColumn)) continue;
                    if (!TABLES.contains(source) && !COLUMNS.containsKey(source))
                        throw new SQLException("Unexpected formal-resource FK into team schema: " + source);
                    if (!TABLES.contains(source) && !rs.getString("FK_NAME").toLowerCase(Locale.ROOT).startsWith("fk_team_"))
                        throw new SQLException("Unexpected chat FK into retired schema: " + source);
                    var key = new ForeignKey(source, rs.getString("FK_NAME"));
                    if (!keys.contains(key)) keys.add(key);
                }
            }
        }
        var triggers = preflightTriggers(c, h2, schema);
        // Resolve and validate CHECK dependencies before the first nontransactional DDL.
        record Check(String table, String name) {}
        var checks = new ArrayList<Check>();
        var uniqueKeys = new ArrayList<Check>();
        for (String table : COLUMNS.keySet()) {
            try (var p = c.prepareStatement("SELECT t.constraint_name,c.check_clause FROM information_schema.table_constraints t "
                    + "JOIN information_schema.check_constraints c ON c.constraint_schema=t.constraint_schema "
                    + "AND c.constraint_name=t.constraint_name WHERE t.table_schema=? AND t.table_name=? AND t.constraint_type='CHECK'")) {
                p.setString(1, schema); p.setString(2, physicalTables.getOrDefault(table, table));
                try (var rs = p.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        boolean known = Set.of("ck_team_session", "ck_team_runtime_mode", "ck_team_message_b1_b3").contains(name.toLowerCase(Locale.ROOT));
                        if (known) checks.add(new Check(table, name));
                        else if (retiredDependency(table, rs.getString(2)))
                            throw new SQLException("Unexpected CHECK on retired chat columns: " + name);
                    }
                }
            }
            try (var p = c.prepareStatement("SELECT t.constraint_name,k.column_name FROM information_schema.table_constraints t "
                    + "JOIN information_schema.key_column_usage k ON k.constraint_schema=t.constraint_schema "
                    + "AND k.constraint_name=t.constraint_name AND k.table_name=t.table_name "
                    + "WHERE t.table_schema=? AND t.table_name=? AND t.constraint_type IN ('UNIQUE','PRIMARY KEY')")) {
                p.setString(1, schema); p.setString(2, physicalTables.getOrDefault(table, table));
                try (var rs = p.executeQuery()) {
                    while (rs.next()) {
                        if (!COLUMNS.get(table).contains(rs.getString(2).toLowerCase(Locale.ROOT))) continue;
                        String name = rs.getString(1);
                        if (!table.equals("ai_chat_message") || !Set.of("uk_team_message_seq", "uk_team_message_topic", "uk_team_call_message").contains(name.toLowerCase(Locale.ROOT)))
                            throw new SQLException("Unexpected unique key on retired chat columns: " + name);
                        var key = new Check(table, name);
                        if (!uniqueKeys.contains(key)) uniqueKeys.add(key);
                    }
                }
            }
        }
        // Validate identifiers too: a late quote failure must not leave a partly retired schema.
        for (String trigger : triggers) quote(trigger);
        for (var key : keys) { quote(key.table()); quote(key.name()); }
        for (var check : checks) quote(check.name());
        for (var key : uniqueKeys) quote(key.name());
        for (String trigger : new LinkedHashSet<>(triggers)) sql(c, "DROP TRIGGER " + quote(trigger));
        for (var key : keys) sql(c, "ALTER TABLE " + quote(key.table())
                + (h2 ? " DROP CONSTRAINT \"" + key.name() + "\"" : " DROP FOREIGN KEY " + quote(key.name())));
        for (var check : checks) sql(c, "ALTER TABLE " + quote(check.table())
                + (h2 ? " DROP CONSTRAINT \"" + check.name() + "\"" : " DROP CHECK " + quote(check.name())));
        for (var key : uniqueKeys) sql(c, "ALTER TABLE " + quote(key.table())
                + (h2 ? " DROP CONSTRAINT \"" + key.name() + "\"" : " DROP INDEX " + quote(key.name())));
        for (String table : new TreeSet<>(TABLES)) if (present.contains(table)) sql(c, "DROP TABLE " + quote(table));
        if (hasMode) {
            sql(c, "DELETE FROM ai_chat_message WHERE session_id IN (SELECT id FROM ai_chat_session WHERE mode='GROUP')");
            sql(c, "DELETE FROM ai_chat_session WHERE mode='GROUP'");
        }
        for (var entry : COLUMNS.entrySet()) {
            var columns = names(c, "SELECT column_name FROM information_schema.columns WHERE table_schema=? AND LOWER(table_name)='" + entry.getKey() + "'", schema);
            for (String column : new TreeSet<>(entry.getValue())) if (columns.contains(column))
                sql(c, "ALTER TABLE " + quote(entry.getKey()) + " DROP COLUMN " + quote(column));
        }
    }

    private record Guard(String table, Set<String> events, String definition) {}

    private static Map<String, Guard> chatGuards(boolean h2) {
        var guards = new HashMap<String, Guard>();
        if (h2) {
            for (String table : COLUMNS.keySet()) {
                String team = "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { "
                        + "public void fire(java.sql.Connection c, Object[] o, Object[] n) throws java.sql.SQLException { "
                        + V1_2_4_1__agent_team_immutable_guards.class.getName() + ".check(c,\"" + table + "\",o,n); } }; }";
                guards.put("trg_team_" + table, new Guard(table,
                        table.equals("ai_chat_message") ? Set.of("INSERT", "UPDATE") : Set.of("UPDATE"), team));
                for (String prefix : List.of("b3", "b4")) {
                    String owner = prefix.equals("b3") ? V1_2_8_1__agent_team_consultation_guards.class.getName()
                            : V1_2_11_1__agent_team_bound_facts_guards.class.getName();
                    String source = "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "
                            + owner + ".check(c,\"" + table + "\",o,n); } }; }";
                    guards.put("trg_" + prefix + "_" + table, new Guard(table, Set.of("INSERT", "UPDATE"), source));
                }
            }
        } else {
            // SHA-256 of SQL tokens from the frozen V4/V8/V11 production generators.
            // Whitespace, identifier quoting and SQL keyword case may differ in metadata;
            // string literals and every operator/token must still match exactly.
            addMysql(guards, "trg_team_ai_chat_session", "ai_chat_session", "UPDATE", "7433a5c3f5542486df0df748139900a247a77a2ff8b5df7a61554485ca57fff4");
            addMysql(guards, "trg_team_ai_chat_message", "ai_chat_message", "UPDATE", "b7b856295e109107b76db6507fc797f8150d24aae02bc423108b6150d51746e5");
            addMysql(guards, "trg_team_message_insert", "ai_chat_message", "INSERT", "19e812e8f67c9ebe645f97342aa828b587d8d362dbaa047c018cb2dddc5b9881");
            addMysql(guards, "trg_b3_ai_chat_session_insert", "ai_chat_session", "INSERT", "ec4b69c78060977657e5fdf390ef9edfaae08729d9d1b4b3bd7a0d40ce2c6311");
            addMysql(guards, "trg_b3_ai_chat_session_update", "ai_chat_session", "UPDATE", "457ebba4076cc6e39c5b5014220676cc30095bfae3554ca5ab00f80c938da2e3");
            addMysql(guards, "trg_b3_ai_chat_message_insert", "ai_chat_message", "INSERT", "a0d549ac7cd3f40b46675f5c0b3851011d0dc0225956cd493a3003be885e6e3f");
            addMysql(guards, "trg_b3_ai_chat_message_update", "ai_chat_message", "UPDATE", "2125a07480c9b97e2228281bc171753f5b10f79f2f7dfccfd40073e89e59d22b");
            for (String event : List.of("INSERT", "UPDATE")) {
                addMysql(guards, "trg_b4_ai_chat_session_" + event.toLowerCase(Locale.ROOT), "ai_chat_session", event, "f7f40d15f61affb34c1d410845dbc527231747c918f494e4eb1930005ac69ea9");
                addMysql(guards, "trg_b4_ai_chat_message_" + event.toLowerCase(Locale.ROOT), "ai_chat_message", event, "13807e733759e887127d224095036b8ead254b3ea29b0126f36e3b7e21bf4b5e");
            }
            String ledger = "BEGIN IF NOT (CAST(OLD.work_item_id AS BINARY) <=> CAST(NEW.work_item_id AS BINARY)) OR NOT (CAST(OLD.run_id AS BINARY) <=> CAST(NEW.run_id AS BINARY)) OR NOT (CAST(OLD.call_id AS BINARY) <=> CAST(NEW.call_id AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_IMMUTABLE'; END IF; END";
            addMysql(guards, "trg_ledger_ai_chat_message", "ai_chat_message", "UPDATE", fingerprint(ledger));
        }
        return guards;
    }

    private static void addMysql(Map<String, Guard> guards, String name, String table, String event, String digest) {
        guards.put(name, new Guard(table, Set.of(event), digest));
    }

    static List<String> preflightTriggers(Connection c, boolean h2, String schema) throws SQLException {
        Map<String, String> sources = h2 ? h2TriggerSources(c, schema) : Map.of();
        var events = new HashMap<String, Set<String>>();
        var drop = new ArrayList<String>();
        var guards = chatGuards(h2);
        String query = "SELECT trigger_name,event_object_table,event_manipulation,action_timing,action_orientation,"
                + (h2 ? "java_class" : "action_statement") + " FROM information_schema.triggers WHERE trigger_schema=?";
        try (var p = c.prepareStatement(query)) {
            p.setString(1, schema);
            try (var rs = p.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1), table = rs.getString(2).toLowerCase(Locale.ROOT);
                    String body = h2 ? sources.getOrDefault(name, Objects.toString(rs.getString(6), "")) : rs.getString(6);
                    if (TABLES.contains(table)) { drop.add(name); continue; }
                    Guard guard = guards.get(name.toLowerCase(Locale.ROOT));
                    if (guard != null) {
                        if (!matchesChatGuard(h2, name, table, rs.getString(3), rs.getString(4), rs.getString(5), body))
                            throw new SQLException("Legacy chat trigger definition changed: " + name);
                        events.computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new HashSet<>()).add(rs.getString(3).toUpperCase(Locale.ROOT));
                        drop.add(name);
                    } else if (retiredDependency(table, body) || (h2 && COLUMNS.containsKey(table))) {
                        // Java handlers can use ordinal row access or dynamic SQL; their dependencies
                        // cannot be established from JAVA_CLASS (which is NULL for AS source).
                        throw new SQLException("Unreviewed trigger may depend on retired schema: " + name);
                    }
                }
            }
        }
        for (var entry : events.entrySet()) if (!guards.get(entry.getKey()).events().equals(entry.getValue()))
            throw new SQLException("Legacy chat trigger events changed: " + entry.getKey());
        return drop;
    }

    static boolean matchesChatGuard(boolean h2, String name, String table, String event, String timing, String orientation, String body) {
        Guard guard = chatGuards(h2).get(name.toLowerCase(Locale.ROOT));
        return guard != null && guard.table().equalsIgnoreCase(table) && guard.events().contains(event.toUpperCase(Locale.ROOT))
                && "BEFORE".equalsIgnoreCase(timing) && "ROW".equalsIgnoreCase(orientation) && body != null
                && (h2 ? guard.definition().equals(body) : guard.definition().equals(fingerprint(body)));
    }

    private static Map<String, String> h2TriggerSources(Connection c, String schema) throws SQLException {
        var sources = new HashMap<String, String>();
        // H2 INFORMATION_SCHEMA exposes JAVA_CLASS but omits inline AS source. SCRIPT is
        // consumed only in memory; never log it (even NOPASSWORDS may contain other metadata).
        var pattern = Pattern.compile("CREATE FORCE TRIGGER \\\"([^\\\"]+)\\\"\\.\\\"([^\\\"]+)\\\".* AS '((?:''|[^'])*)';", Pattern.DOTALL);
        try (var s = c.createStatement(); var rs = s.executeQuery("SCRIPT NODATA NOPASSWORDS NOSETTINGS")) {
            while (rs.next()) {
                String ddl = rs.getString(1);
                if (!ddl.startsWith("CREATE FORCE TRIGGER ")) continue;
                var match = pattern.matcher(ddl);
                if (match.matches() && match.group(1).equals(schema)) sources.put(match.group(2), match.group(3).replace("''", "'"));
            }
        }
        return sources;
    }

    static boolean retiredDependency(String table, String body) {
        String text = Objects.toString(body, "").toLowerCase(Locale.ROOT);
        if (text.contains("ai_team_") || text.contains("agent_team")) return true;
        // Include referenced chat tables as well as OLD/NEW on the trigger's own table.
        for (var entry : COLUMNS.entrySet()) if (entry.getKey().equals(table) || text.contains(entry.getKey()))
            for (String column : entry.getValue())
                if (Pattern.compile("(?<![a-z0-9_$])" + column + "(?![a-z0-9_$])").matcher(text).find()) return true;
        return false;
    }

    private static String tokens(String sql) {
        var matcher = Pattern.compile("'(?:(?:'')|(?:\\\\.)|[^'])*'|`[^`]*`|[A-Za-z0-9_$]+|[^\\s]").matcher(sql);
        var result = new ArrayList<String>();
        while (matcher.find()) {
            String token = matcher.group();
            result.add(token.startsWith("'") ? token : token.replace("`", "").toLowerCase(Locale.ROOT));
        }
        return String.join(" ", result);
    }

    private static String fingerprint(String body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(tokens(body).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static Set<String> names(Connection c, String sql, String schema) throws SQLException {
        var result = new TreeSet<String>();
        try (var p = c.prepareStatement(sql)) {
            p.setString(1, schema);
            try (var r = p.executeQuery()) { while (r.next()) result.add(r.getString(1).toLowerCase(Locale.ROOT)); }
        }
        return result;
    }
    private static String quote(String name) throws SQLException {
        if (!name.matches("[a-zA-Z0-9_]+")) throw new SQLException("Unexpected schema identifier");
        return "`" + name + "`";
    }
    private static void sql(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement()) { s.execute(sql); }
    }
}
