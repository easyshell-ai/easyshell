package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.util.*;

/** Snapshot immutability and admission fence; no model/provider integration. */
public class V1_2_6_1__agent_team_model_input_guards extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        Connection c=context.getConnection();
        String product=c.getMetaData().getDatabaseProductName();
        if("H2".equals(product)) {
            for(String table:List.of("ai_team_model_input","ai_team_call","ai_chat_message")) {
                String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,\""+table+"\",o,n); } }; }";
                execute(c,"CREATE TRIGGER trg_model_input_"+table+" BEFORE "+(table.equals("ai_chat_message")?"INSERT":table.equals("ai_team_model_input")?"INSERT, UPDATE, DELETE":"INSERT, UPDATE")+" ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");
            }
        } else if("MySQL".equals(product)) {
            execute(c,"CREATE TRIGGER trg_model_input_immutable BEFORE UPDATE ON ai_team_model_input FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'");
            execute(c,"CREATE TRIGGER trg_model_input_delete BEFORE DELETE ON ai_team_model_input FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_RETAINED'");
            execute(c,"CREATE TRIGGER trg_model_input_insert BEFORE INSERT ON ai_team_model_input FOR EACH ROW BEGIN IF NOT EXISTS ("+eligibleSnapshot("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_INELIGIBLE'; END IF; END");
            execute(c,"CREATE TRIGGER trg_model_input_call_insert BEFORE INSERT ON ai_team_call FOR EACH ROW BEGIN IF NEW.model_input_id IS NULL THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_REQUIRED'; END IF; END");
            execute(c,"CREATE TRIGGER trg_model_input_call_update BEFORE UPDATE ON ai_team_call FOR EACH ROW BEGIN IF NOT (CAST(OLD.model_input_id AS BINARY) <=> CAST(NEW.model_input_id AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'; END IF; IF NEW.model_input_id IS NULL AND NEW.status IN ('RUNNING','SUCCEEDED') AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_REQUIRED'; END IF; END");
            execute(c,"CREATE TRIGGER trg_model_input_message_insert BEFORE INSERT ON ai_chat_message FOR EACH ROW BEGIN IF NEW.provenance_type='AGENT_RUN' AND NOT EXISTS (SELECT 1 FROM ai_team_call WHERE id=NEW.call_id AND model_input_id IS NOT NULL) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_REQUIRED'; END IF; END");
        } else throw new SQLException("Unsupported model input dialect");
    }

    private static String eligibleSnapshot(String row) {
        return "SELECT 1 FROM ai_team_work_item w JOIN ai_chat_session s ON s.id=w.session_id JOIN ai_chat_message m ON m.id="+row+".source_message_id JOIN ai_team_reception_operation reception ON reception.id=m.reception_operation_id "
            +"WHERE w.id="+row+".work_item_id AND w.session_id="+row+".session_id AND w.topic_id="+row+".topic_id "
            +"AND w.parent_work_item_id IS NULL AND w.binding_resource_agent_id IS NULL AND s.resource_agent_id IS NULL "
            +"AND s.team_schema_version=1 AND s.team_enabled_at IS NOT NULL AND s.archived_at IS NULL "
            +"AND "+row+".message_cutoff_seq<=s.last_message_seq AND w.recipient_participant_id="+row+".speaker_participant_id "
            +"AND m.session_id=w.session_id AND m.topic_id=w.topic_id AND m.message_seq IS NOT NULL AND m.message_seq<="+row+".message_cutoff_seq "+sourcePredicate();
    }

    private static String sourcePredicate() {
        return "AND m.provenance_type='USER_SUBMISSION' AND m.sender_kind='USER' AND m.kind='TEXT' "
            +"AND m.sender_user_id=w.initiator_user_id AND m.initiator_user_id=w.initiator_user_id "
            +"AND reception.session_id=w.session_id AND reception.requester_user_id=w.initiator_user_id "
            +"AND reception.operation_type='SEND_MESSAGE' AND reception.status IN ('ACCEPTED','APPLIED')";
    }

    public static void check(Connection c,String table,Object[] old,Object[] next) throws SQLException {
        Map<String,Integer> index=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")) {
            var md=r.getMetaData(); for(int i=1;i<=md.getColumnCount();i++) index.put(md.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if(table.equals("ai_team_model_input")) {
            if(next==null) throw failure("MODEL_INPUT_RETAINED");
            if(old!=null) throw failure("MODEL_INPUT_IMMUTABLE");
            try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_work_item w JOIN ai_chat_session s ON s.id=w.session_id JOIN ai_chat_message m ON m.id=? JOIN ai_team_reception_operation reception ON reception.id=m.reception_operation_id WHERE w.id=? AND w.session_id=? AND w.topic_id=? AND w.parent_work_item_id IS NULL AND w.binding_resource_agent_id IS NULL AND s.resource_agent_id IS NULL AND s.team_schema_version=1 AND s.team_enabled_at IS NOT NULL AND s.archived_at IS NULL AND m.session_id=w.session_id AND m.topic_id=w.topic_id AND m.message_seq IS NOT NULL AND m.message_seq<=? AND ?<=s.last_message_seq AND w.recipient_participant_id=? "+sourcePredicate())) {
                String[] fields={"source_message_id","work_item_id","session_id","topic_id","message_cutoff_seq","message_cutoff_seq","speaker_participant_id"};
                for(int i=0;i<fields.length;i++) p.setObject(i+1,next[index.get(fields[i])]);
                try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw failure("MODEL_INPUT_INELIGIBLE"); }
            }
        } else if(table.equals("ai_team_call")) {
            Object input=next[index.get("model_input_id")];
            if(old!=null && !Objects.equals(old[index.get("model_input_id")],input)) throw failure("MODEL_INPUT_IMMUTABLE");
            if(input==null && (old==null || (List.of("RUNNING","SUCCEEDED").contains(next[index.get("status")]) && !Objects.equals(old[index.get("status")],next[index.get("status")])))) throw failure("MODEL_INPUT_REQUIRED");
        } else if("AGENT_RUN".equals(next[index.get("provenance_type")])) {
            try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_call WHERE id=? AND model_input_id IS NOT NULL")) {
                p.setObject(1,next[index.get("call_id")]);
                try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw failure("MODEL_INPUT_REQUIRED"); }
            }
        }
    }
    private static SQLException failure(String code) { return new SQLException(code,"45000"); }
    private static void execute(Connection c,String sql) throws SQLException { try(var s=c.createStatement()) { s.execute(sql); } }
}
