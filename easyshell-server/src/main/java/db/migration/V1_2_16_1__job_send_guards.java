package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Permanent send evidence and frozen target guards, implemented for both deployed dialects. */
public class V1_2_16_1__job_send_guards extends BaseJavaMigration {
    private static final List<String> IDENTITY = List.of("job_id", "attempt_id", "task_id", "agent_id", "generation", "connection_id", "auth_kind", "started_at", "lease_until");
    @Override public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        boolean h2 = "H2".equals(c.getMetaData().getDatabaseProductName());
        if (!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName())) throw failure("SEND_DIALECT");
        for (String table : List.of("job_send_attempt", "job", "task_target_snapshot", "task_target_snapshot_item")) {
            if (h2) {
                String source = "org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "
                        + getClass().getName() + ".check(c,\"" + table + "\",o,n); } }; }";
                execute(c, "CREATE TRIGGER trg_send_" + table + " BEFORE INSERT, UPDATE, DELETE ON " + table + " FOR EACH ROW AS '" + source.replace("'", "''") + "'");
            } else {
                for (String event : List.of("INSERT", "UPDATE", "DELETE")) {
                    String body = mysql(table, event);
                    if (!body.isEmpty()) execute(c, "CREATE TRIGGER trg_send_" + table + "_" + event.toLowerCase(Locale.ROOT)
                            + " BEFORE " + event + " ON " + table + " FOR EACH ROW BEGIN " + body + " END");
                }
            }
        }
    }

    private static String reject(String condition, String reason) {
        return "IF " + condition + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='" + reason + "'; END IF; ";
    }
    private static String changed(List<String> columns) {
        return String.join(" OR ", columns.stream().map(col -> "NOT (CAST(OLD." + col + " AS BINARY) <=> CAST(NEW." + col + " AS BINARY))").toList());
    }
    private static String eligible(String prefix) {
        return "EXISTS (SELECT 1 FROM task_target_snapshot s JOIN task_target_snapshot_item i ON i.task_id=s.task_id JOIN task t ON t.id=s.task_id WHERE s.task_id=" + prefix + ".task_id AND s.completed=1 AND s.target_count>0 AND s.target_count=(SELECT COUNT(*) FROM task_target_snapshot_item q WHERE q.task_id=s.task_id) AND CAST(i.agent_id AS BINARY)=CAST(" + prefix + ".agent_id AS BINARY) AND i.generation=" + prefix + ".target_generation)";
    }
    private static String mysql(String table, String event) {
        if (table.equals("job_send_attempt")) {
            if (event.equals("DELETE")) return reject("TRUE", "SEND_APPEND_ONLY");
            String body = reject("CAST(NEW.auth_kind AS BINARY) NOT IN (CAST('LEGACY' AS BINARY),CAST('BOUND' AS BINARY)) OR CAST(NEW.state AS BINARY) NOT IN (CAST('SEND_STARTED' AS BINARY),CAST('UNKNOWN' AS BINARY),CAST('RESULT' AS BINARY)) OR CHAR_LENGTH(TRIM(NEW.attempt_id))=0 OR CHAR_LENGTH(TRIM(NEW.connection_id))=0", "SEND_ENUM");
            if (event.equals("INSERT")) return body + reject("CAST(NEW.state AS BINARY)<>CAST('SEND_STARTED' AS BINARY) OR NOT EXISTS (SELECT 1 FROM job j WHERE CAST(j.id AS BINARY)=CAST(NEW.job_id AS BINARY) AND CAST(j.task_id AS BINARY)=CAST(NEW.task_id AS BINARY) AND CAST(j.agent_id AS BINARY)=CAST(NEW.agent_id AS BINARY) AND j.target_generation=NEW.generation AND j.status=0 AND (j.bound_required=0 OR CAST(NEW.auth_kind AS BINARY)=CAST('BOUND' AS BINARY)))", "SEND_CLAIM_BINDING");
            return body + reject(changed(IDENTITY), "SEND_IMMUTABLE")
                    + reject("NOT ((OLD.state='SEND_STARTED' AND NEW.state IN ('SEND_STARTED','UNKNOWN','RESULT')) OR (OLD.state='UNKNOWN' AND NEW.state IN ('UNKNOWN','RESULT')) OR (OLD.state='RESULT' AND NEW.state='RESULT'))", "SEND_TRANSITION")
                    + reject("OLD.state='RESULT' AND (" + changed(List.of("finished_at", "result_status", "result_exit_code", "result_output")) + ")", "SEND_TERMINAL");
        }
        if (table.equals("job")) {
            if (event.equals("DELETE")) return reject("OLD.target_generation IS NOT NULL", "SEND_JOB_RETAINED");
            String body = reject("NEW.target_generation IS NOT NULL AND NOT " + eligible("NEW"), "SEND_JOB_SNAPSHOT");
            if (event.equals("UPDATE")) body += reject("(OLD.target_generation IS NOT NULL OR NEW.target_generation IS NOT NULL) AND (" + changed(List.of("id","task_id","agent_id","target_generation","bound_required")) + ")", "SEND_JOB_IMMUTABLE")
                    + reject("OLD.target_generation IS NOT NULL AND ((OLD.status<>0 AND NEW.status=0) OR (OLD.status=6 AND NEW.status NOT IN (2,3,4,6)) OR (OLD.status IN (2,3,4,5) AND NEW.status<>OLD.status))", "SEND_JOB_TRANSITION");
            return body;
        }
        if (table.equals("task_target_snapshot")) {
            if (event.equals("INSERT")) return "";
            if (event.equals("DELETE")) return reject("OLD.completed=1", "SEND_SNAPSHOT_RETAINED");
            return reject("OLD.completed=1 AND (" + changed(List.of("task_id","target_count","completed")) + ")", "SEND_SNAPSHOT_IMMUTABLE");
        }
        if (event.equals("INSERT")) return reject("EXISTS (SELECT 1 FROM task_target_snapshot s WHERE s.task_id=NEW.task_id AND s.completed=1)", "SEND_SNAPSHOT_FROZEN");
        return reject("EXISTS (SELECT 1 FROM task_target_snapshot s WHERE s.task_id=OLD.task_id AND s.completed=1)"
                + (event.equals("UPDATE") ? " OR EXISTS (SELECT 1 FROM task_target_snapshot s WHERE s.task_id=NEW.task_id AND s.completed=1)" : ""), "SEND_SNAPSHOT_FROZEN");
    }

    public static void check(Connection c, String table, Object[] old, Object[] next) throws SQLException {
        Map<String,Integer> columns = new HashMap<>();
        try (var s=c.createStatement(); var r=s.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var md=r.getMetaData(); for(int i=1;i<=md.getColumnCount();i++) columns.put(md.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if (table.equals("job_send_attempt")) {
            if(next==null) throw failure("SEND_APPEND_ONLY");
            String state=(String)next[columns.get("state")], kind=(String)next[columns.get("auth_kind")];
            if(!List.of("SEND_STARTED","UNKNOWN","RESULT").contains(state) || !List.of("LEGACY","BOUND").contains(kind)
                    || ((String)next[columns.get("attempt_id")]).isBlank() || ((String)next[columns.get("connection_id")]).isBlank()) throw failure("SEND_ENUM");
            if(old==null) {
                if(!"SEND_STARTED".equals(state) || !exists(c,"SELECT 1 FROM job WHERE id=? AND task_id=? AND agent_id=? AND target_generation=? AND status=0 AND (bound_required=FALSE OR ?='BOUND')",
                        next[columns.get("job_id")],next[columns.get("task_id")],next[columns.get("agent_id")],next[columns.get("generation")],kind)) throw failure("SEND_CLAIM_BINDING");
            } else {
                immutable(columns,old,next,IDENTITY);
                String before=(String)old[columns.get("state")];
                if ((before.equals("RESULT") && !state.equals("RESULT")) || (before.equals("UNKNOWN") && state.equals("SEND_STARTED"))) throw failure("SEND_TRANSITION");
                if(before.equals("RESULT")) immutable(columns,old,next,List.of("finished_at","result_status","result_exit_code","result_output"));
            }
            return;
        }
        if(table.equals("job")) {
            Object generation=next==null?null:next[columns.get("target_generation")];
            if(old!=null && next==null) { if(old[columns.get("target_generation")]!=null) throw failure("SEND_JOB_RETAINED"); return; }
            if(generation!=null && !exists(c,"SELECT 1 FROM task_target_snapshot s JOIN task_target_snapshot_item i ON i.task_id=s.task_id JOIN task t ON t.id=s.task_id WHERE s.completed=1 AND s.target_count>0 AND s.target_count=(SELECT COUNT(*) FROM task_target_snapshot_item q WHERE q.task_id=s.task_id) AND s.task_id=? AND i.agent_id=? AND i.generation=?",next[columns.get("task_id")],next[columns.get("agent_id")],generation)) throw failure("SEND_JOB_SNAPSHOT");
            if(old!=null && (old[columns.get("target_generation")]!=null || generation!=null)) {
                immutable(columns,old,next,List.of("id","task_id","agent_id","target_generation","bound_required"));
                int before=((Number)old[columns.get("status")]).intValue(), after=((Number)next[columns.get("status")]).intValue();
                if((before!=0 && after==0) || (before==6 && !List.of(2,3,4,6).contains(after)) || (List.of(2,3,4,5).contains(before) && before!=after)) throw failure("SEND_JOB_TRANSITION");
            }
            return;
        }
        if(table.equals("task_target_snapshot")) {
            if(old!=null && ((Number)old[columns.get("completed")]).intValue()==1) {
                if(next==null) throw failure("SEND_SNAPSHOT_RETAINED");
                immutable(columns,old,next,List.of("task_id","target_count","completed"));
            }
        } else {
            for(Object[] row : new Object[][]{old,next}) if(row!=null && exists(c,"SELECT 1 FROM task_target_snapshot WHERE task_id=? AND completed=1",row[columns.get("task_id")])) throw failure("SEND_SNAPSHOT_FROZEN");
        }
    }
    private static void immutable(Map<String,Integer> columns,Object[] old,Object[] next,List<String> names) throws SQLException {
        for(String name:names) if(!Objects.deepEquals(old[columns.get(name)],next[columns.get(name)])) throw failure("SEND_IMMUTABLE");
    }
    private static boolean exists(Connection c,String sql,Object... args) throws SQLException {
        try(var p=c.prepareStatement(sql)) { for(int i=0;i<args.length;i++) p.setObject(i+1,args[i]); try(var r=p.executeQuery()) { return r.next(); } }
    }
    private static SQLException failure(String reason) { return new SQLException(reason,"45000"); }
    private static void execute(Connection c,String sql) throws SQLException { try(var s=c.createStatement()) { s.execute(sql); } }
}
