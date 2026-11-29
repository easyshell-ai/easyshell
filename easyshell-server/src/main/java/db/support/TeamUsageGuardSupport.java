package db.support;

import java.sql.*;
import java.util.*;

/** Transitional usage-ledger guards. No Flyway or versioned migration dependency.
 * Budget metadata remains until the unified execution schema replaces this protocol. */
public final class TeamUsageGuardSupport {
    private TeamUsageGuardSupport() {}

    public static String utcNowSql(boolean h2) {
        // Format in UTC before casting; a zone-aware cast alone uses the session zone.
        return h2 ? "CAST(FORMATDATETIME(CURRENT_TIMESTAMP,'yyyy-MM-dd HH:mm:ss.SSSSSS','en','UTC') AS TIMESTAMP(6))" : "UTC_TIMESTAMP(6)";
    }

    public static void installSlotGuard(Connection c, boolean h2) throws SQLException {
        sql(c, "DROP TRIGGER " + (h2 ? "trg_model_slot_slot" : "trg_model_slot_insert"));
        if (h2) sql(c, h2Trigger("trg_model_slot_slot", "ai_team_model_slot", "checkSlot"));
        else sql(c, mysqlSlotInsert());
    }

    public static void installToolGuard(Connection c, boolean h2) throws SQLException {
        sql(c, "DROP TRIGGER " + (h2 ? "trg_durable_ai_team_tool_call" : "trg_durable_ai_team_tool_call_insert"));
        if (h2) sql(c, h2Trigger("trg_durable_ai_team_tool_call", "ai_team_tool_call", "checkTool"));
        else sql(c, mysqlToolInsert());
    }

    public static String h2Trigger(String name, String table, String method) {
        String source = "org.h2.api.Trigger create(){return new org.h2.api.Trigger(){public void fire(java.sql.Connection c,Object[] o,Object[] n)throws java.sql.SQLException{"
                + TeamUsageGuardSupport.class.getName() + "." + method + "(c,o,n);}};}";
        return "CREATE TRIGGER " + name + " BEFORE INSERT, UPDATE, DELETE ON " + table + " FOR EACH ROW AS '" + source.replace("'", "''") + "'";
    }

    public static void checkSlot(Connection c, Object[] old, Object[] next) throws SQLException {
        if (next == null) throw error("MODEL_SLOT_RETAINED");
        Map<String, Object> n = row(c, "ai_team_model_slot", next);
        if (old != null) {
            var o = row(c, "ai_team_model_slot", old);
            for (String key : List.of("id", "budget_root_work_item_id", "work_item_id", "delegation_tool_call_id", "budget_mode"))
                if (!Objects.equals(o.get(key), n.get(key))) throw error("MODEL_SLOT_IMMUTABLE");
            long before = number(o, "reserved_tokens"), after = number(n, "reserved_tokens");
            boolean was = (Boolean) o.get("settled"), settled = (Boolean) n.get("settled");
            if (number(n, "generation") != Math.addExact(number(o, "generation"), 1)
                    || was && (!settled || after < before) || !was && !settled && after > before
                    || o.get("model_call_id") != null && !Objects.equals(o.get("model_call_id"), n.get("model_call_id")))
                throw error("MODEL_SLOT_IMMUTABLE");
        } else {
            try (var p = c.prepareStatement("SELECT w.budget_mode FROM ai_team_model_budget b JOIN ai_team_work_item w ON w.id=b.root_work_item_id WHERE b.root_work_item_id=? FOR UPDATE")) {
                p.setObject(1, n.get("budget_root_work_item_id"));
                try (var r = p.executeQuery()) {
                    if (!r.next() || !Objects.equals(r.getString(1), n.get("budget_mode"))) throw error("MODEL_SLOT_RELATION");
                }
            }
        }
        if (!exists(c, slotRelation("n"), n)) throw error("MODEL_SLOT_RELATION");
    }

    public static String mysqlSlotInsert() {
        return "CREATE TRIGGER trg_model_slot_insert BEFORE INSERT ON ai_team_model_slot FOR EACH ROW BEGIN DECLARE root_id VARCHAR(64); DECLARE mode_value VARCHAR(16); SELECT b.root_work_item_id INTO root_id FROM ai_team_model_budget b WHERE b.root_work_item_id=NEW.budget_root_work_item_id FOR UPDATE; SELECT w.budget_mode INTO mode_value FROM ai_team_work_item w WHERE w.id=root_id; IF root_id IS NULL OR CAST(mode_value AS BINARY)<>CAST(NEW.budget_mode AS BINARY) OR NOT EXISTS (" + slotRelation("NEW") + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_SLOT_RELATION'; END IF; END";
    }

    private static String root(String w) {
        return "(CASE WHEN " + w + ".routing_version=1 THEN (SELECT t.work_item_id FROM ai_team_routing_target t WHERE t.plan_id=" + w + ".routing_plan_id AND t.work_item_id IS NOT NULL AND t.ordinal=(SELECT MIN(t2.ordinal) FROM ai_team_routing_target t2 WHERE t2.plan_id=" + w + ".routing_plan_id AND t2.work_item_id IS NOT NULL)) ELSE " + w + ".root_work_item_id END)";
    }

    private static String charge(String m, String n) {
        return n + ".settled=(" + m + ".settlement_state='SETTLED') AND " + n + ".reserved_tokens=CASE WHEN " + n + ".budget_mode='ACTUAL_USAGE' THEN 0 WHEN " + m + ".settlement_state='SETTLED' THEN " + m + ".settled_tokens ELSE " + m + ".reserved_tokens END";
    }

    private static String slotRelation(String n) {
        String delegated = n + ".delegation_tool_call_id IS NOT NULL AND EXISTS (SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item p ON p.id=d.parent_work_item_id WHERE d.tool_call_id=" + n + ".delegation_tool_call_id AND d.child_work_item_id=" + n + ".work_item_id AND d.budget_root_work_item_id=" + n + ".budget_root_work_item_id AND d.budget_root_work_item_id=" + root("p") + " AND p.budget_mode=" + n + ".budget_mode AND ((" + n + ".model_call_id IS NULL AND " + n + ".settled=FALSE AND d.reserved_tokens=" + n + ".reserved_tokens) OR EXISTS (SELECT 1 FROM ai_team_call m WHERE m.id=" + n + ".model_call_id AND m.work_item_id=d.child_work_item_id AND m.call_kind='MODEL' AND (" + n + ".budget_mode='ACTUAL_USAGE' OR m.reserved_tokens<=d.reserved_tokens) AND " + charge("m", n) + ")))";
        String direct = n + ".delegation_tool_call_id IS NULL AND EXISTS (SELECT 1 FROM ai_team_call m JOIN ai_team_work_item w ON w.id=m.work_item_id WHERE m.id=" + n + ".model_call_id AND m.call_kind='MODEL' AND w.routing_version IN (1,2) AND w.id=" + n + ".work_item_id AND " + root("w") + "=" + n + ".budget_root_work_item_id AND w.budget_mode=" + n + ".budget_mode AND " + charge("m", n) + ")";
        return "SELECT 1 WHERE ((" + delegated + ") OR (" + direct + "))";
    }

    private static final List<String> TOOL_IMMUTABLE = List.of("id", "session_id", "topic_id", "work_item_id", "run_id", "parent_call_id", "budget_root_work_item_id", "provider_tool_call_id", "tool_name", "tool_version", "intent_digest", "created_at");

    public static void checkTool(Connection c, Object[] old, Object[] next) throws SQLException {
        if (next == null) throw error("TOOL_LEDGER_RETAINED");
        var n = row(c, "ai_team_tool_call", next);
        if (old != null) {
            var o = row(c, "ai_team_tool_call", old);
            for (String key : TOOL_IMMUTABLE)
                if (!Objects.deepEquals(o.get(key), n.get(key))) throw error("TOOL_IMMUTABLE");
            String from = (String) o.get("state"), to = (String) n.get("state");
            if (!("RESERVED".equals(from) && List.of("STARTED", "FAILED").contains(to)
                    || "STARTED".equals(from) && List.of("SUCCEEDED", "FAILED", "UNKNOWN").contains(to))) throw error("TOOL_TRANSITION");
            if (number(n, "revision") != number(o, "revision") + 1) throw error("TOOL_REVISION");
            // Preserve the historical H2 STARTED check exactly; stricter MySQL UPDATE is unchanged.
            if ("STARTED".equals(to)) {
                String query = "SELECT count(*) FROM ai_team_call p JOIN ai_team_work_item w ON w.id=p.work_item_id WHERE p.id=? AND p.call_kind='MODEL' AND p.status='RUNNING' AND w.state='RUNNING' AND w.active_run_id=p.run_id AND w.fence_token=p.admission_fence AND w.lease_expires_at>" + utcNowSql(true) + " AND w.deadline_at>" + utcNowSql(true);
                try (var p = c.prepareStatement(query)) {
                    p.setObject(1, n.get("parent_call_id"));
                    try (var r = p.executeQuery()) { r.next(); if (r.getInt(1) != 1) throw error("TOOL_PARENT_INELIGIBLE"); }
                }
            }
            return;
        }
        if (!"RESERVED".equals(n.get("state")) || number(n, "revision") != 0) throw error("TOOL_INITIAL_STATE");
        Map<String, Object> relationRow = new LinkedHashMap<>();
        for (String key : List.of("parent_call_id", "budget_root_work_item_id", "session_id", "topic_id", "work_item_id", "run_id")) relationRow.put(key, n.get(key));
        if (!exists(c, toolParentRelation("n").replace("UTC_TIMESTAMP(6)", utcNowSql(true)), relationRow)) throw error("TOOL_PARENT_INELIGIBLE");
        reserve(c, "UPDATE ai_team_tool_budget SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE root_work_item_id=?", n.get("budget_root_work_item_id"));
        reserve(c, "UPDATE ai_team_tool_work_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE work_item_id=?", n.get("work_item_id"));
        reserve(c, "UPDATE ai_team_tool_model_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE parent_call_id=?", n.get("parent_call_id"));
    }

    public static String toolParentRelation(String n) {
        return "SELECT 1 FROM ai_team_call p JOIN ai_team_work_item w ON w.id=p.work_item_id JOIN ai_team_run r ON r.id=p.run_id "
                + "JOIN ai_team_tool_work_usage u ON u.work_item_id=w.id JOIN ai_team_tool_model_usage m ON m.parent_call_id=p.id JOIN ai_team_tool_policy policy ON policy.work_item_id=w.id "
                + "WHERE p.id=" + n + ".parent_call_id AND p.call_kind='MODEL' AND p.status='RUNNING' AND w.state='RUNNING' AND r.state='RUNNING' "
                + "AND p.run_id=w.active_run_id AND p.admission_fence=w.fence_token AND w.lease_expires_at>UTC_TIMESTAMP(6) AND w.deadline_at>UTC_TIMESTAMP(6) "
                + "AND w.routing_version IN (1,2) AND policy.policy_version=1 AND u.budget_root_work_item_id=" + n + ".budget_root_work_item_id "
                + "AND p.session_id=" + n + ".session_id AND p.topic_id=" + n + ".topic_id AND p.work_item_id=" + n + ".work_item_id AND p.run_id=" + n + ".run_id";
    }

    public static String mysqlToolInsert() {
        String reserve = "UPDATE ai_team_tool_budget SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE root_work_item_id=NEW.budget_root_work_item_id; "
                + "IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_RELATION'; END IF; "
                + "UPDATE ai_team_tool_work_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE work_item_id=NEW.work_item_id AND budget_root_work_item_id=NEW.budget_root_work_item_id; "
                + "IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_ROOT'; END IF; "
                + "UPDATE ai_team_tool_model_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE parent_call_id=NEW.parent_call_id; "
                + "IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; ";
        return "CREATE TRIGGER trg_durable_ai_team_tool_call_insert BEFORE INSERT ON ai_team_tool_call FOR EACH ROW BEGIN IF CAST(NEW.state AS BINARY)<>CAST('RESERVED' AS BINARY) OR NEW.revision<>0 OR NOT EXISTS (" + toolParentRelation("NEW") + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; " + reserve + " END";
    }

    private static Map<String, Object> row(Connection c, String table, Object[] values) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        try (var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var md = r.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) result.put(md.getColumnName(i).toLowerCase(Locale.ROOT), values[i - 1]);
        }
        return result;
    }

    private static boolean exists(Connection c, String relation, Map<String, Object> n) throws SQLException {
        var keys = new ArrayList<>(n.keySet());
        String derived = "(SELECT " + String.join(",", keys.stream().map(k -> "CAST(? AS " + (n.get(k) instanceof Boolean ? "BOOLEAN" : n.get(k) instanceof Number ? "BIGINT" : "VARCHAR") + ") " + k).toList()) + ") n";
        try (var p = c.prepareStatement("SELECT COUNT(*) FROM " + derived + " WHERE EXISTS(" + relation + ")")) {
            for (int i = 0; i < keys.size(); i++) p.setObject(i + 1, n.get(keys.get(i)));
            try (var r = p.executeQuery()) { r.next(); return r.getInt(1) == 1; }
        }
    }

    private static long number(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }
    private static void reserve(Connection c, String query, Object id) throws SQLException {
        try (var p = c.prepareStatement(query)) { p.setObject(1, id); if (p.executeUpdate() != 1) throw error("TOOL_BUDGET_RELATION"); }
    }
    private static SQLException error(String reason) { return new SQLException(reason, "45000"); }
    private static void sql(Connection c, String text) throws SQLException { try (var s = c.createStatement()) { s.execute(text); } }
}
