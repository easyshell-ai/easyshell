package db.support;

import java.sql.*;
import java.util.*;

/** Permanent invocation identity. An uncertain STARTED operation is never made sendable again. */
public final class ResourceToolGuardSupport {
    private ResourceToolGuardSupport() {}
    public static void install(Connection c) throws SQLException {
        if ("H2".equals(c.getMetaData().getDatabaseProductName())) {
            String source = "org.h2.api.Trigger create(){return new org.h2.api.Trigger(){public void fire(java.sql.Connection c,Object[] o,Object[] n)throws java.sql.SQLException{db.support.ResourceToolGuardSupport.check(c,o,n);}};}";
            sql(c, "CREATE TRIGGER trg_resource_tool BEFORE INSERT, UPDATE, DELETE ON ai_resource_tool_call FOR EACH ROW AS '" + source + "'");
        } else {
            sql(c, "CREATE TRIGGER trg_resource_tool_insert BEFORE INSERT ON ai_resource_tool_call FOR EACH ROW BEGIN IF CAST(NEW.state AS BINARY)<>CAST('STARTED' AS BINARY) OR CHAR_LENGTH(TRIM(NEW.invocation_id))=0 OR CHAR_LENGTH(NEW.intent_digest)<>64 OR NEW.result_text IS NOT NULL THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='RESOURCE_TOOL_INITIAL'; END IF; END");
            String frozen = String.join(" OR ", List.of("invocation_id", "intent_digest", "created_at").stream().map(k -> "NOT(CAST(OLD." + k + " AS BINARY)<=>CAST(NEW." + k + " AS BINARY))").toList());
            sql(c, "CREATE TRIGGER trg_resource_tool_update BEFORE UPDATE ON ai_resource_tool_call FOR EACH ROW BEGIN IF " + frozen + " OR CAST(OLD.state AS BINARY)<>CAST('STARTED' AS BINARY) OR CAST(NEW.state AS BINARY)<>CAST('SUCCEEDED' AS BINARY) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='RESOURCE_TOOL_IMMUTABLE'; END IF; END");
            sql(c, "CREATE TRIGGER trg_resource_tool_delete BEFORE DELETE ON ai_resource_tool_call FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='RESOURCE_TOOL_RETAINED'");
        }
    }
    public static void check(Connection c, Object[] old, Object[] next) throws SQLException {
        if (next == null) throw error("RESOURCE_TOOL_RETAINED");
        Map<String,Integer> cols = new HashMap<>();
        try (var s = c.createStatement(); var r = s.executeQuery("SELECT * FROM ai_resource_tool_call WHERE 1=0")) {
            for (int i=1;i<=r.getMetaData().getColumnCount();i++) cols.put(r.getMetaData().getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if (old == null) {
            if (!"STARTED".equals(next[cols.get("state")]) || ((String)next[cols.get("invocation_id")]).isBlank()
                    || ((String)next[cols.get("intent_digest")]).length()!=64 || next[cols.get("result_text")]!=null) throw error("RESOURCE_TOOL_INITIAL");
        } else {
            for (String k : List.of("invocation_id","intent_digest","created_at"))
                if (!Objects.deepEquals(old[cols.get(k)],next[cols.get(k)])) throw error("RESOURCE_TOOL_IMMUTABLE");
            if (!"STARTED".equals(old[cols.get("state")]) || !"SUCCEEDED".equals(next[cols.get("state")])) throw error("RESOURCE_TOOL_IMMUTABLE");
        }
    }
    private static SQLException error(String reason) { return new SQLException(reason,"45000"); }
    private static void sql(Connection c,String text) throws SQLException { try(var s=c.createStatement()){s.execute(text);} }
}
