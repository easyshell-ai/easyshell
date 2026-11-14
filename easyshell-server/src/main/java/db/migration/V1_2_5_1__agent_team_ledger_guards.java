package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** B1 dialect adapter; does not change the frozen P3a migrations. */
public class V1_2_5_1__agent_team_ledger_guards extends BaseJavaMigration {
    private static final Map<String,List<String>> CORE = Map.of(
        "ai_team_work_item", List.of("id","session_id","topic_id","parent_work_item_id","root_work_item_id","depth","consultation_round","recipient_participant_id","initiator_user_id","scope_snapshot_id","scope_schema_version","scope_digest","scope_captured_at","scope_snapshot_json","binding_resource_agent_id","parent_scope_snapshot_id","budget_schema_version","budget_json","max_model_calls","max_tool_calls","max_tokens","max_depth","max_rounds","max_children","max_calls","deadline_at","created_at"),
        "ai_team_run", List.of("id","session_id","topic_id","work_item_id","attempt","created_at"),
        "ai_team_call", List.of("id","session_id","topic_id","work_item_id","run_id","parent_call_id","retry_of_call_id","call_kind","scope_snapshot_id","admission_fence","speaker_participant_id","speaker_agent_identity_id","requester_participant_id","request_digest","reservation_id","reserved_model_calls","reserved_tool_calls","reserved_tokens","created_at"),
        "ai_chat_message", List.of("work_item_id","run_id","call_id")
    );
    @Override public void migrate(Context context) throws Exception {
        Connection c=context.getConnection();
        boolean h2="H2".equals(c.getMetaData().getDatabaseProductName());
        if (!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName())) throw new SQLException("Unsupported ledger dialect");
        String check=messageCheck();
        // ADD CHECK validates all old rows; there is no disabled-constraint interval outside migration.
        execute(c,"ALTER TABLE ai_chat_message ADD CONSTRAINT ck_team_message_b1 CHECK ("+check+")");
        execute(c,"ALTER TABLE ai_chat_message DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_message");
        execute(c,"ALTER TABLE ai_team_event ADD CONSTRAINT ck_team_event_b1 CHECK ("+eventCheck()+")");
        execute(c,"ALTER TABLE ai_team_event DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_event");
        for(String table:CORE.keySet()) {
            if(h2) {
                String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,\""+table+"\",o,n); } }; }";
                execute(c,"CREATE TRIGGER trg_ledger_"+table+" BEFORE "+(table.equals("ai_chat_message")?"INSERT, UPDATE":"UPDATE")+" ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");
            } else {
                String changed=String.join(" OR ",CORE.get(table).stream().map(col->"NOT (CAST(OLD."+col+" AS BINARY) <=> CAST(NEW."+col+" AS BINARY))").toList());
                String extra="";
                if(table.equals("ai_team_call")) {
                    extra="IF OLD.status IN ('SUCCEEDED','FAILED','CANCELLED','UNKNOWN') AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_TERMINAL'; END IF; "
                        +"IF OLD.provider_tool_call_id IS NOT NULL AND NOT (CAST(OLD.provider_tool_call_id AS BINARY) <=> CAST(NEW.provider_tool_call_id AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_IMMUTABLE'; END IF; ";
                    extra += "IF OLD.settlement_state='SETTLED' AND NOT (CAST(OLD.settlement_state AS BINARY) <=> CAST(NEW.settlement_state AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_SETTLEMENT'; END IF; ";
                    extra += "IF OLD.usage_status='NOT_SENT' AND NOT (CAST(OLD.usage_status AS BINARY) <=> CAST(NEW.usage_status AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_USAGE'; END IF; ";
                } else if(!table.equals("ai_chat_message")) {
                    extra="IF OLD.state='FINISHED' AND (NOT (CAST(OLD.state AS BINARY) <=> CAST(NEW.state AS BINARY)) OR NOT (CAST(OLD.outcome AS BINARY) <=> CAST(NEW.outcome AS BINARY))) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_TERMINAL'; END IF; ";
                }
                for(String col:monotonic(table)) extra += "IF NEW."+col+"<OLD."+col+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_REVISION'; END IF; ";
                if(table.equals("ai_team_call") || table.equals("ai_team_run")) {
                    for(String col:List.of("started_at","finished_at")) extra += "IF OLD."+col+" IS NOT NULL AND NOT (CAST(OLD."+col+" AS BINARY) <=> CAST(NEW."+col+" AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_IMMUTABLE'; END IF; ";
                }
                execute(c,"CREATE TRIGGER trg_ledger_"+table+" BEFORE UPDATE ON "+table+" FOR EACH ROW BEGIN IF "+changed+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_IMMUTABLE'; END IF; "+extra+"END");
            }
        }
        if(!h2) execute(c,"CREATE TRIGGER trg_ledger_message_insert BEFORE INSERT ON ai_chat_message FOR EACH ROW BEGIN IF NEW.provenance_type='AGENT_RUN' AND NOT EXISTS (SELECT 1 FROM ai_team_call c JOIN ai_team_work_item w ON w.id=c.work_item_id JOIN ai_team_run r ON r.id=c.run_id WHERE c.id=NEW.call_id AND c.run_id=w.active_run_id AND r.state='RUNNING' AND c.status='SUCCEEDED' AND c.admission_fence=w.fence_token AND w.state='RUNNING' AND w.initiator_user_id=NEW.initiator_user_id) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='LEDGER_RESULT_INELIGIBLE'; END IF; END");
    }

    public static String messageCheck() throws Exception {
        String sql;
        try(var in=V1_2_5_1__agent_team_ledger_guards.class.getResourceAsStream("/db/migration/V1_2_4__agent_team_foundation.sql")) {
            if(in==null) throw new SQLException("Missing frozen P3a schema");
            sql=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        String marker="ADD CONSTRAINT ck_team_message CHECK ";
        int start=sql.indexOf(marker)+marker.length();
        String old=sql.substring(start,sql.indexOf(';',start));
        return "("+old+" AND work_item_id IS NULL AND run_id IS NULL AND call_id IS NULL) OR ("
            +"provenance_type IS NOT NULL AND provenance_type='AGENT_RUN' AND message_seq IS NOT NULL AND message_seq>0 AND topic_id IS NOT NULL "
            +"AND kind IS NOT NULL AND kind IN ('TEXT','PROGRESS','PLAN_PROPOSAL','DECISION_REFERENCE','RESULT') AND payload_schema_version IS NOT NULL AND payload_schema_version=1 "
            +"AND sender_kind IS NOT NULL AND sender_kind='AGENT' AND sender_participant_id IS NOT NULL AND sender_agent_identity_id IS NOT NULL "
            +"AND initiator_user_id IS NOT NULL AND work_item_id IS NOT NULL AND run_id IS NOT NULL AND call_id IS NOT NULL "
            +"AND sender_user_id IS NULL AND sender_producer IS NULL AND reception_operation_id IS NULL AND source_event_id IS NULL AND legacy_message_id IS NULL)";
    }

    public static String eventCheck() throws Exception {
        String sql;
        try(var in=V1_2_5_1__agent_team_ledger_guards.class.getResourceAsStream("/db/migration/V1_2_4__agent_team_foundation.sql")) {
            if(in==null) throw new SQLException("Missing frozen P3a schema");
            sql=new String(in.readAllBytes(),StandardCharsets.UTF_8);
        }
        String marker="CONSTRAINT ck_team_event CHECK ";
        int start=sql.indexOf(marker)+marker.length();
        int end=sql.indexOf(",\n    CONSTRAINT fk_team_event_session",start);
        String old=sql.substring(start,end);
        String original="type IN ('message.created','participant.changed','topic.changed','reception.changed','error')";
        if(!old.contains(original)) throw new SQLException("Frozen event CHECK contract changed");
        return old.replace(original,"type IN ('message.created','participant.changed','topic.changed','reception.changed','error','work_item.changed','run.changed','call.changed')");
    }

    public static void check(Connection c,String table,Object[] old,Object[] next) throws SQLException {
        Map<String,Integer> index=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")) {
            var md=r.getMetaData();
            for(int i=1;i<=md.getColumnCount();i++) index.put(md.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if(old==null) {
            if("AGENT_RUN".equals(next[index.get("provenance_type")])) {
                try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_call c JOIN ai_team_work_item w ON w.id=c.work_item_id JOIN ai_team_run r ON r.id=c.run_id WHERE c.id=? AND c.run_id=w.active_run_id AND r.state='RUNNING' AND c.status='SUCCEEDED' AND c.admission_fence=w.fence_token AND w.state='RUNNING' AND w.initiator_user_id=?")) {
                    p.setObject(1,next[index.get("call_id")]);
                    p.setObject(2,next[index.get("initiator_user_id")]);
                    try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw failure("LEDGER_RESULT_INELIGIBLE"); }
                }
            }
            return;
        }
        for(String col:CORE.get(table)) if(!Objects.deepEquals(old[index.get(col)],next[index.get(col)])) throw failure("LEDGER_IMMUTABLE");
        if(table.equals("ai_team_call")) {
            Object status=old[index.get("status")];
            if(List.of("SUCCEEDED","FAILED","CANCELLED","UNKNOWN").contains(status) && !Objects.equals(status,next[index.get("status")])) throw failure("LEDGER_TERMINAL");
            int provider=index.get("provider_tool_call_id");
            if(old[provider]!=null && !Objects.equals(old[provider],next[provider])) throw failure("LEDGER_IMMUTABLE");
            if("SETTLED".equals(old[index.get("settlement_state")]) && !"SETTLED".equals(next[index.get("settlement_state")])) throw failure("LEDGER_SETTLEMENT");
            if("NOT_SENT".equals(old[index.get("usage_status")]) && !Objects.equals(old[index.get("usage_status")],next[index.get("usage_status")])) throw failure("LEDGER_USAGE");
        } else if(!table.equals("ai_chat_message") && "FINISHED".equals(old[index.get("state")])) {
            if(!Objects.equals(old[index.get("state")],next[index.get("state")]) || !Objects.equals(old[index.get("outcome")],next[index.get("outcome")])) throw failure("LEDGER_TERMINAL");
        }
        for(String col:monotonic(table)) if(((Number)next[index.get(col)]).longValue()<((Number)old[index.get(col)]).longValue()) throw failure("LEDGER_REVISION");
        if(table.equals("ai_team_call") || table.equals("ai_team_run")) {
            for(String col:List.of("started_at","finished_at")) {
                int i=index.get(col);
                if(old[i]!=null && !Objects.equals(old[i],next[i])) throw failure("LEDGER_IMMUTABLE");
            }
        }
    }
    private static List<String> monotonic(String table) {
        return switch(table) {
            case "ai_team_work_item" -> List.of("revision","budget_revision","fence_token","calls_admitted_total","children_admitted_total","rounds_started_total","consumed_model_calls","consumed_tool_calls","consumed_tokens");
            case "ai_team_run" -> List.of("revision");
            case "ai_team_call" -> List.of("revision","settlement_revision","usage_revision","settled_model_calls","settled_tool_calls","settled_tokens");
            default -> List.of();
        };
    }
    private static SQLException failure(String code) { return new SQLException(code,"45000"); }
    private static void execute(Connection c,String sql) throws SQLException { try(var s=c.createStatement()) { s.execute(sql); } }
}
