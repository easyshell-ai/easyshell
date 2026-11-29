package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Fixed one-round consultation integrity. No scheduler, model or provider access. */
public class V1_2_8_1__agent_team_consultation_guards extends BaseJavaMigration {
    private static final Map<String,List<String>> FROZEN=Map.of(
        "ai_chat_session",List.of("runtime_mode"),
        "ai_team_work_item",List.of("execution_plan","child_slot","root_cancellation_generation","source_planning_call_id","source_decision_digest","parent_reservation_id","parent_reserved_model_calls","parent_reserved_tokens"),
        "ai_team_call",List.of("model_phase","requester_work_item_id","recipient_participant_id","root_admission_fence","root_cancellation_generation"),
        "ai_chat_message",List.of("consultation_call_id")
    );

    @Override public void migrate(Context context) throws Exception {
        Connection c=context.getConnection();
        boolean h2=c.getMetaData().getDatabaseProductName().equals("H2");
        if(!h2 && !c.getMetaData().getDatabaseProductName().equals("MySQL")) throw failure("UNSUPPORTED_DIALECT");
        replaceCheck(c,h2,"ai_team_work_item","ck_team_work_shape",workCheck());
        replaceCheck(c,h2,"ai_team_run","ck_team_run",extract("V1_2_5__agent_team_execution_ledger.sql","ck_team_run").replace("'WAITING_USER','PAUSED'","'WAITING_USER','WAITING_CHILDREN','PAUSED'"));
        replaceCheck(c,h2,"ai_team_call","ck_team_call",callCheck());
        replaceCheck(c,h2,"ai_chat_message","ck_team_message_b1",messageCheck());
        replaceCheck(c,h2,"ai_team_message_mention","ck_team_mention","purpose IN ('ADDRESS','CONSULT') AND ordinal>=0");
        execute(c,"ALTER TABLE ai_team_model_input ADD CONSTRAINT ck_team_input_b3 CHECK ("+inputCheck()+")");
        String inputBounds=extract("V1_2_6__agent_team_model_input.sql","ck_team_model_input")
            .replace("input_schema_version=1","((model_phase='SINGLE' AND input_schema_version=1) OR (model_phase IN ('PLANNING','EXPERT','SUMMARY') AND input_schema_version=2))");
        replaceCheck(c,h2,"ai_team_model_input","ck_team_model_input",inputBounds);
        execute(c,"ALTER TABLE ai_chat_session ADD CONSTRAINT ck_team_runtime_mode CHECK (runtime_mode IN ('ROOT_ONLY','CONSULTATION_V1'))");
        execute(c,"ALTER TABLE ai_team_model_input DROP "+(h2?"CONSTRAINT ":"INDEX ")+"uk_team_model_input_work");
        // Known earlier triggers are replaced only where the accepted B3 contract changes their predicate.
        for(String name:h2?List.of("trg_ledger_ai_chat_message","trg_model_input_ai_team_model_input","trg_model_input_ai_team_call","trg_model_input_ai_chat_message")
                :List.of("trg_ledger_message_insert","trg_model_input_insert","trg_model_input_call_insert","trg_model_input_call_update","trg_model_input_message_insert")) execute(c,"DROP TRIGGER "+name);
        for(String table:List.of("ai_chat_session","ai_team_work_item","ai_team_call","ai_chat_message","ai_team_model_input","ai_team_message_mention")) {
            if(h2) {
                String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,\""+table+"\",o,n); } }; }";
                execute(c,"CREATE TRIGGER trg_b3_"+table+" BEFORE INSERT, UPDATE"+(table.equals("ai_team_model_input")?", DELETE":"")+" ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");
            } else {
                execute(c,renderUtcNow(mysqlInsert(table),false));
                execute(c,mysqlUpdate(table));
            }
        }
    }

    private static String workCheck() throws Exception {
        String old=extract("V1_2_5__agent_team_execution_ledger.sql","ck_team_work_shape");
        String common="revision>=0 AND budget_revision>=0 AND fence_token>=0 AND cancellation_generation>=0 AND scope_schema_version=1 AND budget_schema_version=1 "
            +"AND binding_resource_agent_id IS NULL AND max_tool_calls=0 AND reserved_tool_calls=0 AND consumed_tool_calls=0 "
            +"AND max_tokens>0 AND reserved_tokens>=0 AND consumed_tokens>=0 AND reserved_model_calls>=0 AND consumed_model_calls>=0 AND reserved_model_calls<=max_model_calls-consumed_model_calls "
            +"AND calls_admitted_total>=0 AND calls_admitted_total<=max_calls AND children_admitted_total>=0 AND children_admitted_total<=max_children AND rounds_started_total>=0 AND rounds_started_total<=max_rounds "
            +"AND ((state='FINISHED' AND outcome IS NOT NULL AND outcome IN ('COMPLETED','PARTIAL','FAILED','CANCELLED','UNKNOWN') AND collaboration_stage='FINISHED') OR (state IN ('QUEUED','RUNNING','WAITING_CHILDREN','PAUSED','CANCELLING') AND outcome IS NULL AND collaboration_stage IN ('PLANNING','CONSULTING','SUMMARIZING'))) "
            +"AND ((lease_owner_id IS NULL AND lease_expires_at IS NULL) OR (lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL AND fence_token>0)) "
            +"AND (state<>'RUNNING' OR (active_run_id IS NOT NULL AND lease_owner_id IS NOT NULL AND lease_expires_at IS NOT NULL)) "
            +"AND (state<>'WAITING_CHILDREN' OR (collaboration_stage='CONSULTING' AND active_run_id IS NULL AND lease_owner_id IS NULL AND lease_expires_at IS NULL))";
        String empty="child_slot IS NULL AND root_cancellation_generation IS NULL AND source_planning_call_id IS NULL AND source_decision_digest IS NULL AND parent_reservation_id IS NULL AND parent_reserved_model_calls IS NULL AND parent_reserved_tokens IS NULL AND parent_settlement_state IS NULL AND parent_settlement_revision IS NULL";
        String root="parent_work_item_id IS NULL AND parent_scope_snapshot_id IS NULL AND root_work_item_id=id AND depth=0 AND consultation_round=0 AND "+empty+" AND max_model_calls=4 AND max_calls=6 AND max_depth=1 AND max_rounds=1 AND max_children=2";
        String child="parent_work_item_id IS NOT NULL AND parent_work_item_id=root_work_item_id AND parent_scope_snapshot_id IS NOT NULL AND root_work_item_id<>id AND depth=1 AND consultation_round=1 "
            +"AND child_slot IS NOT NULL AND child_slot IN (1,2) AND root_cancellation_generation IS NOT NULL AND root_cancellation_generation>=0 AND source_planning_call_id IS NOT NULL AND source_decision_digest IS NOT NULL "
            +"AND parent_reservation_id IS NOT NULL AND parent_reserved_model_calls IS NOT NULL AND parent_reserved_model_calls=1 AND parent_reserved_tokens IS NOT NULL AND parent_reserved_tokens>0 "
            +"AND parent_settlement_state IS NOT NULL AND parent_settlement_revision IS NOT NULL AND ((parent_settlement_state='RESERVED' AND parent_settlement_revision=0) OR (parent_settlement_state='SETTLED' AND parent_settlement_revision>0)) "
            +"AND max_model_calls=1 AND max_calls=2 AND max_depth=0 AND max_rounds=0 AND max_children=0 AND collaboration_stage IN ('CONSULTING','FINISHED') AND state<>'WAITING_CHILDREN'";
        return "(execution_plan='SINGLE_MODEL' AND collaboration_stage='NONE' AND cancellation_generation>=0 AND "+empty+" AND "+old+") OR (execution_plan='ONE_ROUND_TWO_EXPERTS' AND "+common+" AND (("+root+") OR ("+child+")))";
    }

    private static String callCheck() throws Exception {
        String old=extract("V1_2_5__agent_team_execution_ledger.sql","ck_team_call");
        String model=old.replace("call_kind='MODEL' AND parent_call_id IS NULL","call_kind='MODEL'")
            .replace("status='SUCCEEDED' AND settled_model_calls=1", "status IN ('SUCCEEDED','FAILED') AND settled_model_calls=1")
            .replace("status='SUCCEEDED' AND finished_at IS NOT NULL AND settlement_state IN ('RESERVED','SETTLED')", "status IN ('SUCCEEDED','FAILED') AND finished_at IS NOT NULL AND settlement_state IN ('RESERVED','SETTLED')")
            .replace("status IN ('FAILED','CANCELLED') AND finished_at IS NOT NULL AND settlement_state='SETTLED'", "status='CANCELLED' AND finished_at IS NOT NULL AND settlement_state='SETTLED'");
        return "("+model+" AND model_phase IS NOT NULL AND model_phase IN ('SINGLE','PLANNING','EXPERT','SUMMARY') AND requester_work_item_id IS NULL AND recipient_participant_id IS NULL AND root_admission_fence IS NULL AND root_cancellation_generation IS NULL "
            +"AND ((decision_schema_version IS NULL AND decision_json IS NULL AND decision_digest IS NULL) OR (model_phase='PLANNING' AND status='SUCCEEDED' AND decision_schema_version IS NOT NULL AND decision_schema_version=1 AND decision_json IS NOT NULL AND decision_digest IS NOT NULL AND OCTET_LENGTH(decision_json)<=32768))) "
            +"OR (call_kind='CONSULTATION' AND model_phase IS NULL AND model_input_id IS NULL AND parent_call_id IS NOT NULL AND retry_of_call_id IS NULL "
            +"AND requester_work_item_id IS NOT NULL AND recipient_participant_id IS NOT NULL AND root_admission_fence IS NOT NULL AND root_admission_fence>0 AND admission_fence=root_admission_fence AND root_cancellation_generation IS NOT NULL AND root_cancellation_generation>=0 "
            +"AND decision_schema_version IS NULL AND decision_json IS NULL AND decision_digest IS NULL AND provider_tool_call_id IS NULL AND revision>=0 "
            +"AND reserved_model_calls=0 AND reserved_tool_calls=0 AND reserved_tokens=0 AND settled_model_calls=0 AND settled_tool_calls=0 AND settled_tokens=0 AND usage_revision=0 AND usage_status='UNKNOWN' AND usage_json IS NULL "
            +"AND ((status IN ('QUEUED','RUNNING','UNKNOWN') AND settlement_state='RESERVED' AND settlement_revision=0) OR (status IN ('SUCCEEDED','FAILED','CANCELLED') AND settlement_state='SETTLED' AND settlement_revision>0)) "
            +"AND ((status IN ('QUEUED','RUNNING') AND finished_at IS NULL) OR (status IN ('SUCCEEDED','FAILED','CANCELLED','UNKNOWN') AND finished_at IS NOT NULL)) AND (status<>'RUNNING' OR started_at IS NOT NULL))";
    }

    private static String messageCheck() throws Exception {
        String old=V1_2_5_1__agent_team_ledger_guards.messageCheck();
        String expanded=old.replace("'DECISION_REFERENCE','RESULT'","'DECISION_REFERENCE','RESULT','CONSULTATION_REQUEST','CONSULTATION_REPLY'");
        return "("+expanded+") AND ((kind IS NULL AND consultation_call_id IS NULL) OR (kind IS NOT NULL AND kind NOT IN ('CONSULTATION_REQUEST','CONSULTATION_REPLY') AND consultation_call_id IS NULL) "
            +"OR (kind IN ('CONSULTATION_REQUEST','CONSULTATION_REPLY') AND provenance_type IS NOT NULL AND provenance_type='AGENT_RUN' AND consultation_call_id IS NOT NULL AND payload_json IS NOT NULL AND OCTET_LENGTH(payload_json)<=32768 "
            +"AND (kind<>'CONSULTATION_REQUEST' OR (call_id=consultation_call_id AND CHAR_LENGTH(content)<=4000 AND OCTET_LENGTH(content)<=12000)) AND (kind<>'CONSULTATION_REPLY' OR reply_to_message_id IS NOT NULL)))";
    }

    private static String inputCheck() {
        String slotsNull="slot1_child_work_item_id IS NULL AND slot1_consultation_call_id IS NULL AND slot1_expert_call_id IS NULL AND slot1_reply_message_id IS NULL AND slot1_missing_reason IS NULL AND slot2_child_work_item_id IS NULL AND slot2_consultation_call_id IS NULL AND slot2_expert_call_id IS NULL AND slot2_reply_message_id IS NULL AND slot2_missing_reason IS NULL";
        String summary="slot1_child_work_item_id IS NOT NULL AND slot2_child_work_item_id IS NOT NULL AND slot1_child_work_item_id<>slot2_child_work_item_id AND slot1_consultation_call_id IS NOT NULL AND slot2_consultation_call_id IS NOT NULL AND slot1_consultation_call_id<>slot2_consultation_call_id";
        for(int i=1;i<=2;i++) summary+=" AND ((slot"+i+"_expert_call_id IS NOT NULL AND slot"+i+"_reply_message_id IS NOT NULL AND slot"+i+"_missing_reason IS NULL) OR (slot"+i+"_reply_message_id IS NULL AND slot"+i+"_missing_reason IS NOT NULL AND slot"+i+"_missing_reason IN ('FAILED','CANCELLED','REMOTE_UNKNOWN')))";
        return "((model_phase IN ('SINGLE','PLANNING') AND base_input_id IS NULL AND consultation_call_id IS NULL AND source_planning_call_id IS NULL AND source_decision_digest IS NULL AND "+slotsNull+") "
            +"OR (model_phase='EXPERT' AND base_input_id IS NOT NULL AND consultation_call_id IS NOT NULL AND source_planning_call_id IS NOT NULL AND source_decision_digest IS NOT NULL AND "+slotsNull+") "
            +"OR (model_phase='SUMMARY' AND base_input_id IS NOT NULL AND consultation_call_id IS NULL AND source_planning_call_id IS NOT NULL AND source_decision_digest IS NOT NULL AND "+summary+"))";
    }

    private static String extract(String file,String name) throws Exception {
        String text;
        try(var in=V1_2_8_1__agent_team_consultation_guards.class.getResourceAsStream("/db/migration/"+file)) { if(in==null) throw failure("MIGRATION_RESOURCE_MISSING"); text=new String(in.readAllBytes(),StandardCharsets.UTF_8); }
        int start=text.indexOf("CONSTRAINT "+name+" CHECK");
        if(start<0) throw failure("CONSTRAINT_CONTRACT_CHANGED");
        start=text.indexOf('(',start); int depth=0;
        for(int i=start;i<text.length();i++) { if(text.charAt(i)=='(')depth++; else if(text.charAt(i)==')' && --depth==0)return text.substring(start,i+1); }
        throw failure("CONSTRAINT_CONTRACT_CHANGED");
    }
    private static void replaceCheck(Connection c,boolean h2,String table,String name,String body) throws SQLException {
        execute(c,"ALTER TABLE "+table+" ADD CONSTRAINT "+name+"_b3 CHECK ("+body+")");
        execute(c,"ALTER TABLE "+table+" DROP "+(h2?"CONSTRAINT ":"CHECK ")+name);
    }

    private static String mysqlInsert(String table) { return "CREATE TRIGGER trg_b3_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN "+mysqlValidation(table)+" END"; }
    private static String mysqlUpdate(String table) {
        List<String> cols=FROZEN.getOrDefault(table,List.of());
        String checks=canonicalMysql(table,true);
        if(!cols.isEmpty()) checks+="IF "+String.join(" OR ",cols.stream().map(k->"NOT (CAST(OLD."+k+" AS BINARY) <=> CAST(NEW."+k+" AS BINARY))").toList())+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_IMMUTABLE'; END IF; ";
        if(table.equals("ai_team_model_input")) checks="SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'; ";
        if(table.equals("ai_team_call")) checks+= "IF OLD.decision_digest IS NOT NULL AND (NOT (CAST(OLD.decision_digest AS BINARY) <=> CAST(NEW.decision_digest AS BINARY)) OR NOT (CAST(OLD.decision_json AS BINARY) <=> CAST(NEW.decision_json AS BINARY)) OR NOT (OLD.decision_schema_version <=> NEW.decision_schema_version)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_DECISION_IMMUTABLE'; END IF; IF NOT (CAST(OLD.model_input_id AS BINARY) <=> CAST(NEW.model_input_id AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'; END IF; "
            +"IF NEW.call_kind='MODEL' AND NEW.model_input_id IS NULL AND NEW.status IN ('RUNNING','SUCCEEDED') AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_REQUIRED'; END IF; "
            +"IF NEW.call_kind='CONSULTATION' AND NEW.status IN ('SUCCEEDED','FAILED','UNKNOWN') AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) AND NOT EXISTS ("+consultationCurrent("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCELLATION_GENERATION'; END IF; ";
        if(table.equals("ai_team_work_item")) checks+="IF NEW.cancellation_generation<OLD.cancellation_generation THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCELLATION_GENERATION'; END IF; IF OLD.parent_settlement_state='SETTLED' AND (NOT (CAST(OLD.parent_settlement_state AS BINARY) <=> CAST(NEW.parent_settlement_state AS BINARY)) OR NEW.parent_settlement_revision<OLD.parent_settlement_revision) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_PARENT_SETTLEMENT'; END IF; IF NOT (CAST(OLD.collaboration_stage AS BINARY) <=> CAST(NEW.collaboration_stage AS BINARY)) AND NOT ((OLD.collaboration_stage='PLANNING' AND NEW.collaboration_stage IN ('CONSULTING','FINISHED')) OR (OLD.collaboration_stage='CONSULTING' AND NEW.collaboration_stage IN ('SUMMARIZING','FINISHED')) OR (OLD.collaboration_stage='SUMMARIZING' AND NEW.collaboration_stage='FINISHED')) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_STAGE'; END IF; ";
        if(table.equals("ai_team_call")) checks+="IF NEW.call_kind='MODEL' AND NEW.status='RUNNING' AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) AND NOT EXISTS ("+modelAdmission("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_RELATION'; END IF; ";
        if(table.equals("ai_team_call")) checks+="IF NEW.call_kind='CONSULTATION' AND NEW.status='CANCELLED' AND NOT (CAST(OLD.status AS BINARY) <=> CAST(NEW.status AS BINARY)) AND NOT EXISTS ("+consultationCancellation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCEL_EVIDENCE'; END IF; ";
        return "CREATE TRIGGER trg_b3_"+table+"_update BEFORE UPDATE ON "+table+" FOR EACH ROW BEGIN "+(checks.isEmpty()?"DO 0;":checks)+" END";
    }

    private static String consultationCurrent(String n) {
        return "SELECT 1 FROM ai_team_work_item root JOIN ai_chat_session s ON s.id=root.session_id WHERE root.id="+n+".requester_work_item_id AND root.cancellation_generation="+n+".root_cancellation_generation AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND s.archived_at IS NULL";
    }
    private static String consultationCancellation(String n) {
        return "SELECT 1 FROM ai_team_work_item root WHERE root.id="+n+".requester_work_item_id AND (root.state='CANCELLING' OR (root.state='FINISHED' AND root.outcome='CANCELLED') OR (root.cancellation_generation>"+n+".root_cancellation_generation AND "+n+".error_reason IS NOT NULL AND "+n+".error_reason IN ('CANCEL_REQUESTED','ARCHIVED','DEADLINE_EXCEEDED')))";
    }

    private static String mysqlValidation(String table) {
        List<String> rules=predicates(table,"NEW");
        return canonicalMysql(table,false)+(rules.isEmpty()?"DO 0;":String.join(" ",rules.stream().map(p->"IF NOT EXISTS ("+p+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_RELATION'; END IF;").toList()));
    }
    private static Map<String,List<String>> enums(String table) {
        return switch(table) {
            case "ai_chat_session" -> Map.of("runtime_mode",List.of("ROOT_ONLY","CONSULTATION_V1"));
            case "ai_team_work_item" -> Map.of("execution_plan",List.of("SINGLE_MODEL","ONE_ROUND_TWO_EXPERTS"),"collaboration_stage",List.of("NONE","PLANNING","CONSULTING","SUMMARIZING","FINISHED"),"parent_settlement_state",List.of("RESERVED","SETTLED"));
            case "ai_team_call", "ai_team_model_input" -> table.equals("ai_team_call")?Map.of("model_phase",List.of("SINGLE","PLANNING","EXPERT","SUMMARY")):Map.of("model_phase",List.of("SINGLE","PLANNING","EXPERT","SUMMARY"),"slot1_missing_reason",List.of("FAILED","CANCELLED","REMOTE_UNKNOWN"),"slot2_missing_reason",List.of("FAILED","CANCELLED","REMOTE_UNKNOWN"));
            case "ai_chat_message" -> Map.of("kind",List.of("TEXT","PROGRESS","PLAN_PROPOSAL","DECISION_REFERENCE","RESULT","CONSULTATION_REQUEST","CONSULTATION_REPLY"));
            case "ai_team_message_mention" -> Map.of("purpose",List.of("ADDRESS","CONSULT"));
            default -> Map.of();
        };
    }
    private static String canonicalMysql(String table,boolean update) {
        StringBuilder sql=new StringBuilder();
        enums(table).forEach((col,values)->sql.append("IF NEW.").append(col).append(" IS NOT NULL ").append(update?"AND NOT (CAST(OLD."+col+" AS BINARY) <=> CAST(NEW."+col+" AS BINARY)) ":"").append("AND NOT (").append(String.join(" OR ",values.stream().map(v->"CAST(NEW."+col+" AS BINARY)=CAST('"+v+"' AS BINARY)").toList())).append(") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_ENUM'; END IF; "));
        return sql.toString();
    }

    private static List<String> predicates(String table,String n) {
        // Shared relational SQL is also executed by H2: database FK proves identity, guards prove roles/stage.
        return switch(table) {
            case "ai_team_work_item" -> List.of(workPredicate(n));
            case "ai_team_call" -> List.of(leaseUtcPlaceholder(callPredicate(n)),"SELECT 1 WHERE "+n+".call_kind<>'CONSULTATION' OR ("+n+".status='RUNNING' AND "+n+".settlement_state='RESERVED' AND "+n+".revision=0 AND "+n+".settlement_revision=0)");
            case "ai_chat_message" -> List.of(leaseUtcPlaceholder(messagePredicate(n)));
            case "ai_team_model_input" -> List.of(inputPredicate(n));
            case "ai_team_message_mention" -> List.of("SELECT 1 WHERE "+n+".purpose='ADDRESS' OR EXISTS (SELECT 1 FROM ai_chat_message m JOIN ai_team_call q ON q.id=m.consultation_call_id WHERE m.id="+n+".message_id AND m.session_id="+n+".session_id AND m.kind='CONSULTATION_REQUEST' AND m.provenance_type='AGENT_RUN' AND q.call_kind='CONSULTATION' AND q.recipient_participant_id="+n+".participant_id)");
            default -> List.of();
        };
    }
    private static String leaseUtcPlaceholder(String sql) {
        // Only the two explicit UTC LocalDateTime lease comparisons are rewritten.
        return sql.replace("root.lease_expires_at>CURRENT_TIMESTAMP", "root.lease_expires_at>__UTC_NOW__");
    }
    public static String utcNowSql(boolean h2) {
        // H2 casts TIMESTAMP WITH TIME ZONE back through the session zone; format UTC first.
        return h2 ? "CAST(FORMATDATETIME(CURRENT_TIMESTAMP,'yyyy-MM-dd HH:mm:ss.SSSSSS','en','UTC') AS TIMESTAMP(6))" : "UTC_TIMESTAMP(6)";
    }
    private static String renderUtcNow(String sql,boolean h2) {
        return sql.replace("__UTC_NOW__",utcNowSql(h2));
    }

    private static String workPredicate(String n) {
        return "SELECT 1 WHERE "+n+".execution_plan='SINGLE_MODEL' OR EXISTS (SELECT 1 FROM ai_chat_session s WHERE s.id="+n+".session_id AND s.runtime_mode='CONSULTATION_V1' AND s.resource_agent_id IS NULL AND (("+n+".parent_work_item_id IS NULL) OR EXISTS (SELECT 1 FROM ai_team_work_item root JOIN ai_team_call plan ON plan.id="+n+".source_planning_call_id WHERE root.id="+n+".parent_work_item_id AND root.id="+n+".root_work_item_id AND root.session_id="+n+".session_id AND root.topic_id="+n+".topic_id AND root.execution_plan='ONE_ROUND_TWO_EXPERTS' AND root.cancellation_generation="+n+".root_cancellation_generation AND root.state='RUNNING' AND root.collaboration_stage='PLANNING' AND plan.work_item_id=root.id AND plan.model_phase='PLANNING' AND plan.status='SUCCEEDED' AND plan.decision_digest="+n+".source_decision_digest AND root.initiator_user_id="+n+".initiator_user_id AND root.coordinator_participant_id="+n+".coordinator_participant_id AND root.scope_snapshot_id="+n+".parent_scope_snapshot_id)))";
    }

    private static String callPredicate(String n) {
        return "SELECT 1 WHERE EXISTS ("+rawCallPredicate(n)+") AND ("+n+".call_kind<>'MODEL' OR EXISTS ("+modelAdmission(n)+"))";
    }
    private static String modelAdmission(String n) {
        return "SELECT 1 FROM ai_team_work_item w JOIN ai_team_run r ON r.id="+n+".run_id JOIN ai_chat_session s ON s.id=w.session_id WHERE w.id="+n+".work_item_id AND w.state='RUNNING' AND r.state='RUNNING' AND r.work_item_id=w.id AND w.active_run_id=r.id AND w.fence_token="+n+".admission_fence AND s.archived_at IS NULL AND (("+n+".model_phase='SINGLE' AND w.execution_plan='SINGLE_MODEL') OR ("+n+".model_phase='PLANNING' AND w.collaboration_stage='PLANNING') OR ("+n+".model_phase='SUMMARY' AND w.collaboration_stage='SUMMARIZING') OR ("+n+".model_phase='EXPERT' AND EXISTS (SELECT 1 FROM ai_team_work_item root WHERE root.id=w.parent_work_item_id AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND root.cancellation_generation=w.root_cancellation_generation)))";
    }
    private static String rawCallPredicate(String n) {
        return "SELECT 1 FROM ai_team_work_item w JOIN ai_team_run run ON run.id="+n+".run_id WHERE w.id="+n+".work_item_id AND run.work_item_id=w.id AND (("+n+".call_kind='MODEL' AND "+n+".model_input_id IS NOT NULL AND ((w.execution_plan='SINGLE_MODEL' AND "+n+".model_phase='SINGLE' AND "+n+".parent_call_id IS NULL) OR (w.execution_plan='ONE_ROUND_TWO_EXPERTS' AND ((w.parent_work_item_id IS NULL AND "+n+".model_phase IN ('PLANNING','SUMMARY') AND "+n+".speaker_participant_id=w.coordinator_participant_id AND "+n+".parent_call_id IS NULL) OR (w.parent_work_item_id IS NOT NULL AND "+n+".model_phase='EXPERT' AND "+n+".speaker_participant_id=w.recipient_participant_id AND EXISTS (SELECT 1 FROM ai_team_call q WHERE q.id="+n+".parent_call_id AND q.call_kind='CONSULTATION' AND q.work_item_id=w.id AND q.run_id=run.id AND q.recipient_participant_id="+n+".speaker_participant_id)))))) OR ("+n+".call_kind='CONSULTATION' AND w.parent_work_item_id="+n+".requester_work_item_id AND w.recipient_participant_id="+n+".recipient_participant_id AND w.active_run_id=run.id AND run.state='QUEUED' AND EXISTS (SELECT 1 FROM ai_team_work_item root JOIN ai_team_call plan ON plan.id="+n+".parent_call_id WHERE root.id=w.parent_work_item_id AND root.coordinator_participant_id="+n+".speaker_participant_id AND root.coordinator_participant_id="+n+".requester_participant_id AND root.state='RUNNING' AND root.collaboration_stage='PLANNING' AND root.fence_token="+n+".root_admission_fence AND root.cancellation_generation="+n+".root_cancellation_generation AND root.lease_owner_id IS NOT NULL AND root.lease_expires_at>CURRENT_TIMESTAMP AND plan.work_item_id=root.id AND plan.status='SUCCEEDED' AND plan.model_phase='PLANNING' AND plan.id=w.source_planning_call_id)))";
    }

    private static String messagePredicate(String n) {
        return "SELECT 1 WHERE EXISTS ("+rawMessagePredicate(n)+") AND ("+n+".kind IS NULL OR "+n+".kind<>'CONSULTATION_REPLY' OR EXISTS (SELECT 1 FROM ai_team_call e JOIN ai_team_work_item child ON child.id=e.work_item_id JOIN ai_team_work_item root ON root.id=child.parent_work_item_id JOIN ai_chat_session s ON s.id=root.session_id WHERE e.id="+n+".call_id AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND root.cancellation_generation=child.root_cancellation_generation AND s.archived_at IS NULL))";
    }
    private static String rawMessagePredicate(String n) {
        return "SELECT 1 WHERE "+n+".provenance_type IS NULL OR "+n+".provenance_type<>'AGENT_RUN' OR EXISTS (SELECT 1 FROM ai_team_call c JOIN ai_team_work_item w ON w.id=c.work_item_id JOIN ai_team_run r ON r.id=c.run_id WHERE c.id="+n+".call_id AND w.initiator_user_id="+n+".initiator_user_id AND (("+n+".kind='CONSULTATION_REQUEST' AND c.call_kind='CONSULTATION' AND c.status='RUNNING' AND c.id="+n+".consultation_call_id AND EXISTS (SELECT 1 FROM ai_team_work_item root WHERE root.id=c.requester_work_item_id AND root.state='RUNNING' AND root.fence_token=c.root_admission_fence AND root.cancellation_generation=c.root_cancellation_generation AND root.lease_owner_id IS NOT NULL AND root.lease_expires_at>CURRENT_TIMESTAMP)) OR (c.call_kind='MODEL' AND c.status='SUCCEEDED' AND c.model_input_id IS NOT NULL AND w.active_run_id=r.id AND r.state='RUNNING' AND w.state='RUNNING' AND w.fence_token=c.admission_fence AND (("+n+".kind<>'CONSULTATION_REPLY' AND c.model_phase<>'EXPERT') OR ("+n+".kind='CONSULTATION_REPLY' AND c.model_phase='EXPERT' AND c.parent_call_id="+n+".consultation_call_id AND EXISTS (SELECT 1 FROM ai_chat_message request JOIN ai_team_call q ON q.id=request.call_id JOIN ai_team_work_item root ON root.id=q.requester_work_item_id WHERE request.id="+n+".reply_to_message_id AND request.kind='CONSULTATION_REQUEST' AND q.id=c.parent_call_id AND q.work_item_id=w.id AND root.cancellation_generation=w.root_cancellation_generation AND root.state NOT IN ('CANCELLING','FINISHED') AND root.collaboration_stage='CONSULTING'))))))";
    }

    private static String inputPredicate(String n) {
        return "SELECT 1 WHERE EXISTS ("+rawInputPredicate(n)+") AND ("+n+".model_phase<>'SUMMARY' OR EXISTS (SELECT 1 FROM ai_team_work_item root WHERE root.id="+n+".work_item_id AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND root.active_run_id IS NULL AND root.lease_owner_id IS NULL AND root.lease_expires_at IS NULL))";
    }
    private static String rawInputPredicate(String n) {
        String basic="SELECT 1 FROM ai_team_work_item w JOIN ai_chat_session s ON s.id=w.session_id JOIN ai_chat_message m ON m.id="+n+".source_message_id JOIN ai_team_reception_operation reception ON reception.id=m.reception_operation_id WHERE w.id="+n+".work_item_id AND s.resource_agent_id IS NULL AND w.binding_resource_agent_id IS NULL AND s.team_schema_version=1 AND s.team_enabled_at IS NOT NULL AND s.archived_at IS NULL AND m.session_id=w.session_id AND m.topic_id=w.topic_id AND m.provenance_type='USER_SUBMISSION' AND m.sender_kind='USER' AND m.kind='TEXT' AND m.sender_user_id=w.initiator_user_id AND m.initiator_user_id=w.initiator_user_id AND reception.operation_type='SEND_MESSAGE' AND reception.session_id=w.session_id AND reception.requester_user_id=w.initiator_user_id AND reception.status IN ('ACCEPTED','APPLIED') AND m.message_seq<="+n+".message_cutoff_seq AND "+n+".message_cutoff_seq<=s.last_message_seq AND (("+n+".model_phase IN ('SINGLE','PLANNING') AND w.parent_work_item_id IS NULL AND w.recipient_participant_id="+n+".speaker_participant_id) OR ("+n+".model_phase IN ('EXPERT','SUMMARY') AND EXISTS (SELECT 1 FROM ai_team_model_input base JOIN ai_team_call plan ON plan.id="+n+".source_planning_call_id WHERE base.id="+n+".base_input_id AND base.model_phase='PLANNING' AND base.work_item_id=w.root_work_item_id AND base.source_message_id="+n+".source_message_id AND plan.work_item_id=base.work_item_id AND plan.model_phase='PLANNING' AND plan.status='SUCCEEDED' AND plan.decision_digest="+n+".source_decision_digest) AND (("+n+".model_phase='EXPERT' AND w.parent_work_item_id IS NOT NULL AND w.recipient_participant_id="+n+".speaker_participant_id AND EXISTS (SELECT 1 FROM ai_team_call q WHERE q.id="+n+".consultation_call_id AND q.work_item_id=w.id AND q.call_kind='CONSULTATION' AND q.recipient_participant_id="+n+".speaker_participant_id)) OR ("+n+".model_phase='SUMMARY' AND w.parent_work_item_id IS NULL AND w.coordinator_participant_id="+n+".speaker_participant_id";
        for(int i=1;i<=2;i++) basic+=" AND "+slotPredicate(n,i);
        return basic+"))))";
    }

    private static String slotPredicate(String n,int slot) {
        return "EXISTS (SELECT 1 FROM ai_team_work_item success_child JOIN ai_team_call success_q ON success_q.id="+n+".slot"+slot+"_consultation_call_id WHERE success_child.id="+n+".slot"+slot+"_child_work_item_id AND ("+n+".slot"+slot+"_reply_message_id IS NULL OR (success_child.state='FINISHED' AND success_child.outcome='COMPLETED' AND success_q.status='SUCCEEDED'))) AND "+rawSlotPredicate(n,slot);
    }
    private static String rawSlotPredicate(String n,int slot) {
        String p=n+".slot"+slot+"_";
        return "EXISTS (SELECT 1 FROM ai_team_work_item child JOIN ai_team_call q ON q.id="+p+"consultation_call_id WHERE child.id="+p+"child_work_item_id AND child.parent_work_item_id=w.id AND child.child_slot="+slot+" AND child.root_cancellation_generation=w.cancellation_generation AND child.state='FINISHED' AND q.work_item_id=child.id AND q.call_kind='CONSULTATION' AND q.status IN ('SUCCEEDED','FAILED','CANCELLED','UNKNOWN') AND (("+p+"reply_message_id IS NOT NULL AND EXISTS (SELECT 1 FROM ai_chat_message reply JOIN ai_team_call e ON e.id=reply.call_id WHERE reply.id="+p+"reply_message_id AND reply.kind='CONSULTATION_REPLY' AND reply.consultation_call_id=q.id AND e.id="+p+"expert_call_id AND e.work_item_id=child.id AND e.parent_call_id=q.id AND e.status='SUCCEEDED' AND reply.message_seq<="+n+".message_cutoff_seq)) OR ("+p+"reply_message_id IS NULL AND (("+p+"missing_reason='FAILED' AND child.outcome='FAILED' AND q.status='FAILED') OR ("+p+"missing_reason='CANCELLED' AND child.outcome='CANCELLED' AND q.status='CANCELLED') OR ("+p+"missing_reason='REMOTE_UNKNOWN' AND child.outcome='UNKNOWN' AND q.status='UNKNOWN')) AND ("+p+"expert_call_id IS NULL OR EXISTS (SELECT 1 FROM ai_team_call e WHERE e.id="+p+"expert_call_id AND e.work_item_id=child.id AND e.parent_call_id=q.id AND e.status IN ('FAILED','CANCELLED','UNKNOWN'))))))";
    }

    public static void check(Connection c,String table,Object[] old,Object[] next) throws SQLException {
        Map<String,Integer> indexes=new HashMap<>();
        Map<String,String> types=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")) { var md=r.getMetaData(); for(int i=1;i<=md.getColumnCount();i++){String k=md.getColumnName(i).toLowerCase(Locale.ROOT);indexes.put(k,i-1);types.put(k,switch(md.getColumnType(i)){case java.sql.Types.BIGINT -> "BIGINT";case java.sql.Types.INTEGER -> "INTEGER";case java.sql.Types.TIMESTAMP -> "TIMESTAMP";default -> "VARCHAR";});} }
        if(table.equals("ai_team_model_input") && old!=null) throw failure(next==null?"MODEL_INPUT_RETAINED":"MODEL_INPUT_IMMUTABLE");
        for(var e:enums(table).entrySet()) {Object value=next[indexes.get(e.getKey())];if(value!=null && (old==null || !Objects.equals(old[indexes.get(e.getKey())],value)) && !e.getValue().contains(value))throw failure("B3_ENUM");}
        if(old!=null) {
            for(String col:FROZEN.getOrDefault(table,List.of())) if(!Objects.deepEquals(old[indexes.get(col)],next[indexes.get(col)])) throw failure("B3_IMMUTABLE");
            if(table.equals("ai_chat_message")) V1_2_5_1__agent_team_ledger_guards.check(c,table,old,next);
            if(table.equals("ai_team_call")) {
                if(!Objects.equals(old[indexes.get("model_input_id")],next[indexes.get("model_input_id")]))throw failure("MODEL_INPUT_IMMUTABLE");
                if(old[indexes.get("decision_digest")]!=null) for(String col:List.of("decision_digest","decision_json","decision_schema_version"))if(!Objects.deepEquals(old[indexes.get(col)],next[indexes.get(col)]))throw failure("B3_DECISION_IMMUTABLE");
                if(next[indexes.get("model_input_id")]==null && "MODEL".equals(next[indexes.get("call_kind")]) && List.of("RUNNING","SUCCEEDED").contains(next[indexes.get("status")]) && !Objects.equals(old[indexes.get("status")],next[indexes.get("status")]))throw failure("MODEL_INPUT_REQUIRED");
                if("CONSULTATION".equals(next[indexes.get("call_kind")]) && List.of("SUCCEEDED","FAILED","UNKNOWN").contains(next[indexes.get("status")]) && !Objects.equals(old[indexes.get("status")],next[indexes.get("status")])) {
                    try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_work_item root JOIN ai_chat_session s ON s.id=root.session_id WHERE root.id=? AND root.cancellation_generation=? AND root.state='WAITING_CHILDREN' AND root.collaboration_stage='CONSULTING' AND s.archived_at IS NULL")) {
                        p.setObject(1,next[indexes.get("requester_work_item_id")]);p.setObject(2,next[indexes.get("root_cancellation_generation")]);
                        try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw failure("B3_CANCELLATION_GENERATION");}
                    }
                }
                if("CONSULTATION".equals(next[indexes.get("call_kind")]) && "CANCELLED".equals(next[indexes.get("status")]) && !Objects.equals(old[indexes.get("status")],next[indexes.get("status")])) {
                    try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_work_item root WHERE root.id=? AND (root.state='CANCELLING' OR (root.state='FINISHED' AND root.outcome='CANCELLED') OR (root.cancellation_generation>? AND ? IN ('CANCEL_REQUESTED','ARCHIVED','DEADLINE_EXCEEDED')))")) {
                        p.setObject(1,next[indexes.get("requester_work_item_id")]);p.setObject(2,next[indexes.get("root_cancellation_generation")]);p.setObject(3,next[indexes.get("error_reason")]);
                        try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw failure("B3_CANCEL_EVIDENCE");}
                    }
                }
            }
            if(table.equals("ai_team_work_item")) {
                if(((Number)next[indexes.get("cancellation_generation")]).longValue()<((Number)old[indexes.get("cancellation_generation")]).longValue())throw failure("B3_CANCELLATION_GENERATION");
                if("SETTLED".equals(old[indexes.get("parent_settlement_state")]) && (!Objects.equals(old[indexes.get("parent_settlement_state")],next[indexes.get("parent_settlement_state")]) || ((Number)next[indexes.get("parent_settlement_revision")]).longValue()<((Number)old[indexes.get("parent_settlement_revision")]).longValue()))throw failure("B3_PARENT_SETTLEMENT");
                String from=old[indexes.get("collaboration_stage")].toString(),to=next[indexes.get("collaboration_stage")].toString();
                if(!from.equals(to) && !((from.equals("PLANNING") && List.of("CONSULTING","FINISHED").contains(to)) || (from.equals("CONSULTING") && List.of("SUMMARIZING","FINISHED").contains(to)) || (from.equals("SUMMARIZING") && to.equals("FINISHED"))))throw failure("B3_STAGE");
            }
            if(!(table.equals("ai_team_call") && "MODEL".equals(next[indexes.get("call_kind")]) && "RUNNING".equals(next[indexes.get("status")]) && !Objects.equals(old[indexes.get("status")],next[indexes.get("status")])))return;
        }
        for(String rule:old==null?predicates(table,"n"):List.of(modelAdmission("n"))) {
            // A one-row derived table exposes NEW values to the same relational predicates as MySQL.
            List<String> cols=new ArrayList<>(indexes.keySet()); Collections.sort(cols);
            String row="(SELECT "+String.join(",",cols.stream().map(k->"CAST(? AS "+types.get(k)+") AS "+k).toList())+") n";
            String query="SELECT count(*) FROM "+row+" WHERE EXISTS ("+rule+")";
            try(var p=c.prepareStatement(renderUtcNow(query,true))) {
                for(int i=0;i<cols.size();i++)p.setObject(i+1,next[indexes.get(cols.get(i))]);
                try(var r=p.executeQuery()) {r.next();if(r.getInt(1)!=1)throw failure("B3_RELATION");}
            }
        }
    }
    private static SQLException failure(String code) {return new SQLException(code,"45000");}
    private static void execute(Connection c,String sql)throws SQLException{try(var s=c.createStatement()){s.execute(sql);}}
}
