package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Durable companion invariants; the original MODEL ledger and its budget guards are untouched. */
public class V1_2_14_1__agent_team_durable_tool_guards extends BaseJavaMigration {
    private static final Map<String,List<String>> IMMUTABLE=Map.of(
            "ai_team_tool_policy",List.of("work_item_id","policy_version","source_message_id","source_reception_id","max_root_calls","created_at","parent_policy_work_item_id"),
            "ai_team_tool_budget",List.of("root_work_item_id","max_calls"),
            "ai_team_tool_work_usage",List.of("work_item_id","budget_root_work_item_id"),
            "ai_team_tool_model_usage",List.of("parent_call_id"),
            "ai_team_tool_call",List.of("id","session_id","topic_id","work_item_id","run_id","parent_call_id","budget_root_work_item_id","provider_tool_call_id","tool_name","tool_version","intent_digest","created_at"));

    @Override public void migrate(Context context) throws Exception {
        var connection=context.getConnection();
        boolean h2="H2".equals(connection.getMetaData().getDatabaseProductName());
        if(!h2 && !"MySQL".equals(connection.getMetaData().getDatabaseProductName())) throw error("TOOL_DIALECT_UNSUPPORTED");
        for(String table:new TreeSet<>(IMMUTABLE.keySet())) {
            if(h2) {
                String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,\""+table+"\",o,n); } }; }";
                sql(connection,"CREATE TRIGGER trg_durable_"+table+" BEFORE INSERT, UPDATE, DELETE ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");
            } else {
                sql(connection,"CREATE TRIGGER trg_durable_"+table+"_delete BEFORE DELETE ON "+table+" FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_LEDGER_RETAINED'");
                String changed=String.join(" OR ",IMMUTABLE.get(table).stream().map(col->"NOT (CAST(OLD."+col+" AS BINARY) <=> CAST(NEW."+col+" AS BINARY))").toList());
                String body="IF "+changed+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_IMMUTABLE'; END IF; ";
                if(table.equals("ai_team_tool_policy")) body+="SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_POLICY_IMMUTABLE'; ";
                else if(table.equals("ai_team_tool_call")) {
                    body+="IF NOT (CAST(NEW.state AS BINARY) IN (CAST('RESERVED' AS BINARY),CAST('STARTED' AS BINARY),CAST('SUCCEEDED' AS BINARY),CAST('FAILED' AS BINARY),CAST('UNKNOWN' AS BINARY))) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_STATE_INVALID'; END IF; ";
                    body+="IF NOT ("+transition("OLD","NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_TRANSITION'; END IF; ";
                    body+="IF NEW.revision<>OLD.revision+1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_REVISION'; END IF; ";
                    body+="IF NEW.state='STARTED' AND NOT EXISTS ("+parentRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; ";
                } else body+="IF NEW.admitted_calls<OLD.admitted_calls OR NEW.consumed_calls<OLD.consumed_calls THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_MONOTONIC'; END IF; ";
                sql(connection,"CREATE TRIGGER trg_durable_"+table+"_update BEFORE UPDATE ON "+table+" FOR EACH ROW BEGIN "+body+"END");
                if(table.equals("ai_team_tool_call")) sql(connection,"CREATE TRIGGER trg_durable_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF CAST(NEW.state AS BINARY)<>CAST('RESERVED' AS BINARY) OR NEW.revision<>0 OR NOT EXISTS ("+parentRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; "+mysqlReserve()+" END");
                if(table.equals("ai_team_tool_policy")) sql(connection,"CREATE TRIGGER trg_durable_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF (NEW.parent_policy_work_item_id IS NULL AND (NOT EXISTS ("+policyRelation("NEW").replace("__UTC_NOW__",V1_2_8_1__agent_team_consultation_guards.utcNowSql(false))+") OR EXISTS(SELECT 1 FROM ai_team_work_item w WHERE w.id=NEW.work_item_id AND w.routing_version=2 AND w.id<>"+mysqlRootId("w.session_id","NEW.source_reception_id")+"))) OR (NEW.parent_policy_work_item_id IS NOT NULL AND NOT EXISTS ("+inheritance("NEW",false)+")) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_POLICY_SOURCE'; END IF; END");
                if(table.equals("ai_team_tool_budget")) sql(connection,"CREATE TRIGGER trg_durable_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF NEW.admitted_calls<>0 OR NEW.reserved_calls<>0 OR NEW.consumed_calls<>0 OR NOT EXISTS (SELECT 1 FROM ai_team_tool_policy p WHERE p.work_item_id=NEW.root_work_item_id AND p.max_root_calls=NEW.max_calls) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_POLICY'; END IF; END");
                if(table.equals("ai_team_tool_work_usage")) sql(connection,"CREATE TRIGGER trg_durable_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF NEW.admitted_calls<>0 OR NEW.reserved_calls<>0 OR NEW.consumed_calls<>0 OR NOT EXISTS ("+usageRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_ROOT'; END IF; END");
                if(table.equals("ai_team_tool_model_usage")) sql(connection,"CREATE TRIGGER trg_durable_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF NEW.admitted_calls<>0 OR NEW.reserved_calls<>0 OR NEW.consumed_calls<>0 OR NOT EXISTS (SELECT 1 FROM ai_team_call p JOIN ai_team_tool_policy policy ON policy.work_item_id=p.work_item_id WHERE p.id=NEW.parent_call_id AND p.call_kind='MODEL' AND p.status='RUNNING') THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; END");
            }
        }
    }
    private static String transition(String o,String n) {
        return "("+o+".state='RESERVED' AND "+n+".state IN ('STARTED','FAILED')) OR ("+o+".state='STARTED' AND "+n+".state IN ('SUCCEEDED','FAILED','UNKNOWN'))";
    }
    private static String parentRelation(String n) {
        return "SELECT 1 FROM ai_team_call p JOIN ai_team_work_item w ON w.id=p.work_item_id JOIN ai_team_run r ON r.id=p.run_id "
                +"JOIN ai_team_tool_work_usage u ON u.work_item_id=w.id JOIN ai_team_tool_model_usage m ON m.parent_call_id=p.id JOIN ai_team_tool_policy policy ON policy.work_item_id=w.id "
                +"WHERE p.id="+n+".parent_call_id AND p.call_kind='MODEL' AND p.status='RUNNING' AND w.state='RUNNING' AND r.state='RUNNING' "
                +"AND p.run_id=w.active_run_id AND p.admission_fence=w.fence_token AND w.lease_expires_at>UTC_TIMESTAMP(6) AND w.deadline_at>UTC_TIMESTAMP(6) "
                +"AND w.routing_version IN (1,2) AND policy.policy_version=1 AND u.budget_root_work_item_id="+n+".budget_root_work_item_id "
                +"AND p.session_id="+n+".session_id AND p.topic_id="+n+".topic_id AND p.work_item_id="+n+".work_item_id AND p.run_id="+n+".run_id";
    }
    private static String usageRelation(String n) {
        return "SELECT 1 FROM ai_team_work_item w JOIN ai_team_tool_policy policy ON policy.work_item_id=w.id WHERE w.id="+n+".work_item_id "
                +"AND ((w.routing_version=2 AND w.root_work_item_id="+n+".budget_root_work_item_id) OR (w.routing_version=1 AND "
                +n+".budget_root_work_item_id=(SELECT t.work_item_id FROM ai_team_routing_target t WHERE t.plan_id=w.routing_plan_id AND t.work_item_id IS NOT NULL ORDER BY t.ordinal LIMIT 1)))";
    }
    private static String mysqlReserve() {
        return "UPDATE ai_team_tool_budget SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE root_work_item_id=NEW.budget_root_work_item_id AND admitted_calls<max_calls; "
                +"IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_EXHAUSTED'; END IF; "
                +"UPDATE ai_team_tool_work_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE work_item_id=NEW.work_item_id AND budget_root_work_item_id=NEW.budget_root_work_item_id; "
                +"IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_ROOT'; END IF; "
                +"UPDATE ai_team_tool_model_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE parent_call_id=NEW.parent_call_id; "
                +"IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_PARENT_INELIGIBLE'; END IF; ";
    }
    private static String policyRelation(String n) {
        return "SELECT 1 FROM ai_team_work_item w JOIN ai_chat_message m ON m.id="+n+".source_message_id JOIN ai_team_reception_operation r ON r.id="+n+".source_reception_id "
                +"WHERE w.id="+n+".work_item_id AND w.routing_version IN (1,2) AND w.state='QUEUED' AND w.active_run_id IS NULL AND w.calls_admitted_total=0 "
                +"AND m.session_id=w.session_id AND m.topic_id=w.topic_id "
                +"AND m.sender_kind='USER' AND m.kind='TEXT' AND m.provenance_type='USER_SUBMISSION' AND m.sender_user_id=w.initiator_user_id AND m.initiator_user_id=w.initiator_user_id "
                +"AND r.status='ACCEPTED' AND r.operation_type='SEND_MESSAGE' AND r.requester_user_id=w.initiator_user_id AND r.session_id=w.session_id "
                +"AND r.apply_deadline_at>__UTC_NOW__ AND m.reception_operation_id=r.id "
                +"AND ((w.routing_version=1 AND EXISTS(SELECT 1 FROM ai_team_routing_plan plan JOIN ai_team_routing_target t ON t.plan_id=plan.id AND t.work_item_id=w.id "
                +"WHERE plan.id=w.routing_plan_id AND plan.source_message_id=m.id AND plan.reception_operation_id=r.id AND plan.initiator_user_id=w.initiator_user_id)) "
                +"OR (w.routing_version=2 AND w.routing_plan_id IS NULL AND w.parent_work_item_id IS NULL AND w.root_work_item_id=w.id AND EXISTS(SELECT 1 FROM ai_team_model_input i WHERE i.work_item_id=w.id AND i.source_message_id=m.id AND i.message_cutoff_seq=m.message_seq)))";
    }
    private static String mysqlRootId(String session,String reception) {
        String h="MD5(CONCAT('team-root:',"+session+",':',"+reception+"))";
        return "LOWER(CONCAT(SUBSTRING("+h+",1,8),'-',SUBSTRING("+h+",9,4),'-3',SUBSTRING("+h+",14,3),'-',SUBSTRING('89ab',MOD(CONV(SUBSTRING("+h+",17,1),16,10),4)+1,1),SUBSTRING("+h+",18,3),'-',SUBSTRING("+h+",21,12)))";
    }
    private static String inheritance(String n,boolean h2) {
        String utc=V1_2_8_1__agent_team_consultation_guards.utcNowSql(h2);
        String scope=h2?"TRUE":"((r.binding_resource_agent_id IS NULL AND CAST(r.scope_snapshot_json AS BINARY)=CAST(c.scope_snapshot_json AS BINARY)) OR (r.binding_resource_agent_id IS NOT NULL AND JSON_REMOVE(CAST(r.scope_snapshot_json AS JSON),'$.snapshot.snapshotId','$.snapshot.parentSnapshotId','$.snapshot.work')=JSON_REMOVE(CAST(c.scope_snapshot_json AS JSON),'$.snapshot.snapshotId','$.snapshot.parentSnapshotId','$.snapshot.work') AND JSON_UNQUOTE(JSON_EXTRACT(c.scope_snapshot_json,'$.snapshot.parentSnapshotId'))=r.scope_snapshot_id AND JSON_UNQUOTE(JSON_EXTRACT(c.scope_snapshot_json,'$.snapshot.work.workItemId'))=c.id))";
        return "SELECT 1 FROM ai_team_work_item c JOIN ai_team_work_item r ON r.id=c.parent_work_item_id JOIN ai_team_tool_policy p ON p.work_item_id=r.id JOIN ai_team_call plan ON plan.id=c.source_planning_call_id WHERE c.id="+n+".work_item_id AND r.id="+n+".parent_policy_work_item_id "
                +"AND r.routing_version=2 AND c.routing_version=2 AND c.root_work_item_id=r.id AND r.root_work_item_id=r.id AND r.parent_work_item_id IS NULL "
                +"AND c.child_slot IN (1,2) AND c.depth=1 AND c.consultation_round=1 AND c.state='QUEUED' AND c.calls_admitted_total=0 AND c.active_run_id IS NULL "
                +"AND r.state='RUNNING' AND r.collaboration_stage='PLANNING' AND r.lease_expires_at>"+utc+" AND r.deadline_at>"+utc
                +" AND c.root_cancellation_generation=r.cancellation_generation AND plan.work_item_id=r.id AND plan.call_kind='MODEL' AND plan.model_phase='PLANNING' AND plan.status='SUCCEEDED' AND plan.run_id=r.active_run_id AND plan.admission_fence=r.fence_token "
                +"AND plan.decision_digest=c.source_decision_digest AND c.session_id=r.session_id AND c.topic_id=r.topic_id AND c.initiator_user_id=r.initiator_user_id AND c.deadline_at=r.deadline_at "
                +"AND c.scope_schema_version=r.scope_schema_version AND c.scope_digest=r.scope_digest AND c.scope_captured_at=r.scope_captured_at AND c.parent_scope_snapshot_id=r.scope_snapshot_id AND c.budget_mode=r.budget_mode "
                +"AND ((c.binding_resource_agent_id IS NULL AND r.binding_resource_agent_id IS NULL) OR (c.binding_resource_agent_id=r.binding_resource_agent_id AND c.scope_membership_revision=r.scope_membership_revision)) "
                +"AND p.policy_version="+n+".policy_version AND p.source_message_id="+n+".source_message_id AND p.source_reception_id="+n+".source_reception_id AND p.max_root_calls="+n+".max_root_calls AND "+scope;
    }

    public static void check(Connection c,String table,Object[] old,Object[] next) throws SQLException {
        if(next==null) throw error("TOOL_LEDGER_RETAINED");
        Map<String,Integer> cols=new HashMap<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")) {
            var m=r.getMetaData(); for(int i=1;i<=m.getColumnCount();i++) cols.put(m.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if(old==null) {
            if(table.equals("ai_team_tool_work_usage")) {
                initialCounters(cols,next);
                try(var p=c.prepareStatement("SELECT count(*) FROM (SELECT CAST(? AS VARCHAR) work_item_id,CAST(? AS VARCHAR) budget_root_work_item_id) n WHERE EXISTS ("+usageRelation("n")+")")) {
                    p.setObject(1,next[cols.get("work_item_id")]);p.setObject(2,next[cols.get("budget_root_work_item_id")]);
                    try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw error("TOOL_BUDGET_ROOT");}
                }
                return;
            }
            if(table.equals("ai_team_tool_model_usage")) {
                initialCounters(cols,next);
                try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_call p JOIN ai_team_tool_policy policy ON policy.work_item_id=p.work_item_id WHERE p.id=? AND p.call_kind='MODEL' AND p.status='RUNNING'")) {
                    p.setObject(1,next[cols.get("parent_call_id")]); try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw error("TOOL_PARENT_INELIGIBLE");}
                }
                return;
            }
            if(table.equals("ai_team_tool_budget")) {
                for(String counter:List.of("admitted_calls","reserved_calls","consumed_calls")) if(((Number)next[cols.get(counter)]).intValue()!=0) throw error("TOOL_BUDGET_INITIAL");
                try(var p=c.prepareStatement("SELECT count(*) FROM ai_team_tool_policy WHERE work_item_id=? AND max_root_calls=?")) {
                    p.setObject(1,next[cols.get("root_work_item_id")]);p.setObject(2,next[cols.get("max_calls")]);
                    try(var r=p.executeQuery()) {r.next();if(r.getInt(1)!=1)throw error("TOOL_BUDGET_POLICY");}
                }
                return;
            }
            if(table.equals("ai_team_tool_policy")) {
                if(next[cols.get("parent_policy_work_item_id")]!=null) {
                    String row="(SELECT CAST(? AS VARCHAR) work_item_id,CAST(? AS VARCHAR) parent_policy_work_item_id,CAST(? AS BIGINT) source_message_id,CAST(? AS VARCHAR) source_reception_id,1 policy_version,32 max_root_calls) n";
                    try(var p=c.prepareStatement("SELECT count(*) FROM "+row+" WHERE EXISTS ("+inheritance("n",true)+")")) {
                        for(int i=0;i<4;i++) p.setObject(i+1,next[cols.get(List.of("work_item_id","parent_policy_work_item_id","source_message_id","source_reception_id").get(i))]);
                        try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw error("TOOL_POLICY_INHERITANCE");}
                    }
                    inheritedScope(c,next[cols.get("work_item_id")],next[cols.get("parent_policy_work_item_id")]);return;
                }
                try(var p=c.prepareStatement("SELECT routing_version,session_id FROM ai_team_work_item WHERE id=?")) {
                    p.setObject(1,next[cols.get("work_item_id")]);
                    try(var r=p.executeQuery()) { if(!r.next())throw error("TOOL_POLICY_SOURCE");
                        if(r.getInt(1)==2) {
                            String expected=UUID.nameUUIDFromBytes(("team-root:"+r.getString(2)+":"+next[cols.get("source_reception_id")]).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
                            if(!expected.equals(next[cols.get("work_item_id")]))throw error("TOOL_POLICY_SOURCE");
                        }
                    }
                }
                String relation=policyRelation("n").replace("__UTC_NOW__",V1_2_8_1__agent_team_consultation_guards.utcNowSql(true));
                String row="(SELECT CAST(? AS VARCHAR) work_item_id,CAST(? AS BIGINT) source_message_id,CAST(? AS VARCHAR) source_reception_id) n";
                try(var p=c.prepareStatement("SELECT count(*) FROM "+row+" WHERE EXISTS ("+relation+")")) {
                    p.setObject(1,next[cols.get("work_item_id")]);p.setObject(2,next[cols.get("source_message_id")]);p.setObject(3,next[cols.get("source_reception_id")]);
                    try(var r=p.executeQuery()) {r.next();if(r.getInt(1)!=1)throw error("TOOL_POLICY_SOURCE");}
                }
                return;
            }
            if(!table.equals("ai_team_tool_call")) return;
            if(!"RESERVED".equals(next[cols.get("state")]) || ((Number)next[cols.get("revision")]).longValue()!=0) throw error("TOOL_INITIAL_STATE");
            String q="SELECT count(*) FROM ai_team_call p JOIN ai_team_work_item w ON w.id=p.work_item_id JOIN ai_team_run r ON r.id=p.run_id JOIN ai_team_tool_work_usage u ON u.work_item_id=w.id JOIN ai_team_tool_model_usage m ON m.parent_call_id=p.id JOIN ai_team_tool_policy policy ON policy.work_item_id=w.id WHERE p.id=? AND p.call_kind='MODEL' AND p.status='RUNNING' AND w.state='RUNNING' AND w.routing_version IN (1,2) AND policy.policy_version=1 AND r.state='RUNNING' AND p.run_id=w.active_run_id AND p.admission_fence=w.fence_token AND w.lease_expires_at>__UTC_NOW__ AND w.deadline_at>__UTC_NOW__ AND u.budget_root_work_item_id=? AND p.session_id=? AND p.topic_id=? AND p.work_item_id=? AND p.run_id=?";
            q=q.replace("__UTC_NOW__",V1_2_8_1__agent_team_consultation_guards.utcNowSql(true));
            try(var p=c.prepareStatement(q)) {
                p.setObject(1,next[cols.get("parent_call_id")]); p.setObject(2,next[cols.get("budget_root_work_item_id")]);
                p.setObject(3,next[cols.get("session_id")]);p.setObject(4,next[cols.get("topic_id")]);p.setObject(5,next[cols.get("work_item_id")]);p.setObject(6,next[cols.get("run_id")]);
                try(var r=p.executeQuery()) { r.next(); if(r.getInt(1)!=1) throw error("TOOL_PARENT_INELIGIBLE"); }
            }
            reserve(c,"UPDATE ai_team_tool_budget SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE root_work_item_id=? AND admitted_calls<max_calls",next[cols.get("budget_root_work_item_id")]);
            reserve(c,"UPDATE ai_team_tool_work_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE work_item_id=?",next[cols.get("work_item_id")]);
            reserve(c,"UPDATE ai_team_tool_model_usage SET admitted_calls=admitted_calls+1,reserved_calls=reserved_calls+1 WHERE parent_call_id=?",next[cols.get("parent_call_id")]);
            return;
        }
        for(String column:IMMUTABLE.get(table)) if(!Objects.deepEquals(old[cols.get(column)],next[cols.get(column)])) throw error("TOOL_IMMUTABLE");
        if(table.equals("ai_team_tool_policy")) throw error("TOOL_POLICY_IMMUTABLE");
        if(table.equals("ai_team_tool_call")) {
            String from=(String)old[cols.get("state")],to=(String)next[cols.get("state")];
            // UNKNOWN is terminal here. Only a future authoritative reconciliation API may add
            // an evidence record; direct state rewriting cannot manufacture a successful retry.
            if(!("RESERVED".equals(from) && List.of("STARTED","FAILED").contains(to)
                    || "STARTED".equals(from) && List.of("SUCCEEDED","FAILED","UNKNOWN").contains(to))) throw error("TOOL_TRANSITION");
            if(((Number)next[cols.get("revision")]).longValue()!=((Number)old[cols.get("revision")]).longValue()+1) throw error("TOOL_REVISION");
            if("STARTED".equals(to)) {
                String q="SELECT count(*) FROM ai_team_call p JOIN ai_team_work_item w ON w.id=p.work_item_id WHERE p.id=? AND p.call_kind='MODEL' AND p.status='RUNNING' AND w.state='RUNNING' AND w.active_run_id=p.run_id AND w.fence_token=p.admission_fence AND w.lease_expires_at>"+V1_2_8_1__agent_team_consultation_guards.utcNowSql(true)+" AND w.deadline_at>"+V1_2_8_1__agent_team_consultation_guards.utcNowSql(true);
                try(var p=c.prepareStatement(q)){p.setObject(1,next[cols.get("parent_call_id")]);try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw error("TOOL_PARENT_INELIGIBLE");}}
            }
        } else {
            for(String key:List.of("admitted_calls","consumed_calls"))
                if(((Number)next[cols.get(key)]).longValue()<((Number)old[cols.get(key)]).longValue()) throw error("TOOL_BUDGET_MONOTONIC");
        }
    }
    private static void inheritedScope(Connection c,Object child,Object root)throws SQLException {
        try(var p=c.prepareStatement("SELECT scope_snapshot_json,binding_resource_agent_id FROM ai_team_work_item WHERE id=?")) {
            p.setObject(1,root);String parent;boolean bound;try(var r=p.executeQuery()){r.next();parent=r.getString(1);bound=r.getString(2)!=null;}
            p.setObject(1,child);String inherited;try(var r=p.executeQuery()){r.next();inherited=r.getString(1);}
            if(!bound){if(!Objects.equals(parent,inherited))throw error("TOOL_POLICY_SCOPE");return;}
            try {
                var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
                var a=mapper.readValue(parent,com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec.BoundDocument.class);
                var b=mapper.readValue(inherited,com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec.BoundDocument.class);
                b.snapshot().requireFullInheritance(a.snapshot());if(!a.capture().equals(b.capture()) || !b.snapshot().work().workItemId().equals(child))throw error("TOOL_POLICY_SCOPE");
            }catch(Exception e){throw error("TOOL_POLICY_SCOPE");}
        }
    }
    private static void initialCounters(Map<String,Integer> cols,Object[] next) throws SQLException {
        for(String counter:List.of("admitted_calls","reserved_calls","consumed_calls")) if(((Number)next[cols.get(counter)]).longValue()!=0)throw error("TOOL_BUDGET_INITIAL");
    }
    private static void reserve(Connection c,String sql,Object id) throws SQLException {try(var p=c.prepareStatement(sql)){p.setObject(1,id);if(p.executeUpdate()!=1)throw error("TOOL_BUDGET_EXHAUSTED");}}
    private static SQLException error(String message) { return new SQLException(message,"45000"); }
    private static void sql(Connection c,String text) throws SQLException { try(var s=c.createStatement()) { s.execute(text); } }
}
