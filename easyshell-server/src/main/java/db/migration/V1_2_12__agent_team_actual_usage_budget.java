package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Explicit usage-only mode. Existing relational/immutable triggers remain installed. */
public class V1_2_12__agent_team_actual_usage_budget extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        boolean h2 = "H2".equals(c.getMetaData().getDatabaseProductName());
        if (!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName())) throw failure("BUDGET_DIALECT");
        // Obtain the frozen previous migration's complete predicates, not a guessed partial constraint.
        String work = previous(V1_2_11_1__agent_team_bound_facts_guards.class, "workCheck");
        String input = previous(V1_2_11_1__agent_team_bound_facts_guards.class, "inputCheck");
        String call = previous(V1_2_8_1__agent_team_consultation_guards.class, "callCheck");
        verify(c, h2, "ai_team_work_item", "ck_team_work_shape_b4", work);
        verify(c, h2, "ai_team_model_input", "ck_team_model_input_b4", input);
        verify(c, h2, "ai_team_call", "ck_team_call_b3", call);
        for (String table : List.of("ai_team_work_item", "ai_team_model_input", "ai_team_call"))
            sql(c, "ALTER TABLE " + table + " ADD COLUMN budget_mode varchar(16) NOT NULL DEFAULT 'STRICT'");
        sql(c, "ALTER TABLE ai_team_model_input ADD COLUMN input_count_status varchar(16) NOT NULL DEFAULT 'COUNTED'");
        // Install replacement checks before removing predecessors; all old rows are STRICT.
        replace(c, h2, "ai_team_work_item", "ck_team_work_shape_b4", work.replace("parent_reserved_tokens>0",
                "((budget_mode='STRICT' AND parent_reserved_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND parent_reserved_tokens=0))")
                .replace("max_tokens>0", "((budget_mode='STRICT' AND max_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND max_tokens>=0))"));
        replace(c, h2, "ai_team_call", "ck_team_call_b3", call.replace("reserved_tokens>0",
                "((budget_mode='STRICT' AND reserved_tokens>0) OR (budget_mode='ACTUAL_USAGE' AND reserved_tokens=0))"));
        String inputBounds = input.replace("input_token_count>=0 AND max_input_tokens>0 AND input_token_count<=max_input_tokens",
                "((budget_mode='STRICT' AND input_count_status='COUNTED' AND token_counter IS NOT NULL AND input_token_count IS NOT NULL AND input_token_count>=0 AND max_input_tokens IS NOT NULL AND max_input_tokens>0 AND input_token_count<=max_input_tokens) OR (budget_mode='ACTUAL_USAGE' AND input_count_status='UNKNOWN' AND token_counter IS NULL AND input_token_count IS NULL AND max_input_tokens IS NULL))");
        if (inputBounds.equals(input)) throw failure("BUDGET_INPUT_CONTRACT_CHANGED");
        replace(c, h2, "ai_team_model_input", "ck_team_model_input_b4", inputBounds);
        for (String column : List.of("token_counter", "input_token_count", "max_input_tokens"))
            sql(c, "ALTER TABLE ai_team_model_input " + (h2 ? "ALTER COLUMN " + column + " DROP NOT NULL" : "MODIFY COLUMN " + column + (column.equals("token_counter") ? " varchar(64) NULL" : " bigint NULL")));
        for (String table : List.of("ai_team_work_item", "ai_team_model_input", "ai_team_call")) {
            sql(c, "ALTER TABLE " + table + " ADD CONSTRAINT ck_" + table + "_budget_mode CHECK (budget_mode IN ('STRICT','ACTUAL_USAGE'))");
            if (h2) {
                String source = "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { " + getClass().getName() + ".check(c,\"" + table + "\",o,n); } }; }";
                sql(c, "CREATE TRIGGER trg_budget_" + table + " BEFORE INSERT, UPDATE ON " + table + " FOR EACH ROW AS '" + source.replace("'", "''") + "'");
            } else {
                for (boolean update : List.of(false, true)) {
                    String body = "IF NOT (CAST(NEW.budget_mode AS BINARY)=CAST('STRICT' AS BINARY) OR CAST(NEW.budget_mode AS BINARY)=CAST('ACTUAL_USAGE' AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='BUDGET_MODE'; END IF; ";
                    if (table.equals("ai_team_model_input")) body += "IF NOT (CAST(NEW.input_count_status AS BINARY)=CAST('COUNTED' AS BINARY) OR CAST(NEW.input_count_status AS BINARY)=CAST('UNKNOWN' AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='INPUT_COUNT_STATUS'; END IF; ";
                    if (update) body += "IF NOT (CAST(OLD.budget_mode AS BINARY) <=> CAST(NEW.budget_mode AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='BUDGET_MODE_IMMUTABLE'; END IF; ";
                    body += "IF NOT EXISTS (" + relation(table, "NEW") + ") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='BUDGET_MODE_RELATION'; END IF; ";
                    sql(c, "CREATE TRIGGER trg_budget_" + table + (update ? "_update BEFORE UPDATE" : "_insert BEFORE INSERT") + " ON " + table + " FOR EACH ROW BEGIN " + body + "END");
                }
            }
        }
    }

    private static String relation(String table, String n) {
        if (table.equals("ai_team_work_item")) return "SELECT 1 WHERE " + n + ".parent_work_item_id IS NULL OR EXISTS (SELECT 1 FROM ai_team_work_item p WHERE p.id=" + n + ".parent_work_item_id AND p.budget_mode=" + n + ".budget_mode)";
        return "SELECT 1 FROM ai_team_work_item w WHERE w.id=" + n + ".work_item_id AND w.budget_mode=" + n + ".budget_mode";
    }
    public static void check(Connection c, String table, Object[] old, Object[] next) throws SQLException {
        Map<String,Integer> columns = new LinkedHashMap<>();
        try (var s=c.createStatement(); var r=s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var md=r.getMetaData(); for(int i=1;i<=md.getColumnCount();i++) columns.put(md.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        Object mode=next[columns.get("budget_mode")];
        if (!List.of("STRICT","ACTUAL_USAGE").contains(mode)) throw failure("BUDGET_MODE");
        if (old!=null && !Objects.equals(old[columns.get("budget_mode")], mode)) throw failure("BUDGET_MODE_IMMUTABLE");
        String parent=table.equals("ai_team_work_item") ? "parent_work_item_id" : "work_item_id";
        Object parentId=next[columns.get(parent)];
        if (parentId == null && table.equals("ai_team_work_item")) return;
        try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_work_item WHERE id=? AND budget_mode=?")) {
            p.setObject(1,parentId); p.setObject(2,mode);
            try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw failure("BUDGET_MODE_RELATION"); }
        }
    }
    private static String previous(Class<?> type, String method) throws Exception {
        var m=type.getDeclaredMethod(method); m.setAccessible(true); return (String)m.invoke(null);
    }
    /** Ask the same DB parser to canonicalize the expected expression before comparing the full definition. */
    private static void verify(Connection c, boolean h2, String table, String name, String expected) throws SQLException {
        String actual=clause(c,h2,name);
        String probe="budget_check_probe_" + UUID.randomUUID().toString().replace("-", "");
        try {
            sql(c,"CREATE TABLE " + probe + " AS SELECT * FROM " + table + " WHERE 1=0");
            sql(c,"ALTER TABLE " + probe + " ADD CONSTRAINT " + probe + " CHECK (" + expected + ")");
            if(!actual.equals(clause(c,h2,probe))) throw failure("BUDGET_PREVIOUS_CHECK_DEFINITION");
        } finally { sql(c,"DROP TABLE IF EXISTS " + probe); }
    }
    private static String clause(Connection c, boolean h2, String name) throws SQLException {
        String query=h2 ? "SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND LOWER(CONSTRAINT_NAME)=?"
                : "SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME=?";
        try(var p=c.prepareStatement(query)) { p.setString(1,name.toLowerCase(Locale.ROOT)); try(var r=p.executeQuery()) {
            if(!r.next()) throw failure("BUDGET_PREVIOUS_CHECK_MISSING"); String result=r.getString(1).replaceAll("\\s+"," ").trim();
            if(r.next()) throw failure("BUDGET_PREVIOUS_CHECK_AMBIGUOUS"); return result;
        } }
    }
    private static void replace(Connection c, boolean h2, String table, String old, String expression) throws SQLException {
        sql(c,"ALTER TABLE " + table + " ADD CONSTRAINT " + old + "_usage CHECK (" + expression + ")");
        sql(c,"ALTER TABLE " + table + " DROP " + (h2?"CONSTRAINT ":"CHECK ") + old);
    }
    private static SQLException failure(String reason) { return new SQLException(reason,"45000"); }
    private static void sql(Connection c, String text) throws SQLException { try(var s=c.createStatement()) { s.execute(text); } }
}
