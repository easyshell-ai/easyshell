package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.util.*;

/** Independent bounded MODEL delegation, never implicit provider callbacks or nested tools. */
public class V1_2_17__agent_team_delegation extends BaseJavaMigration {
    @Override public void migrate(Context context)throws Exception {
        var c=context.getConnection();boolean h2=c.getMetaData().getDatabaseProductName().equals("H2");
        if(!h2 && !c.getMetaData().getDatabaseProductName().equals("MySQL"))throw failure("DELEGATION_DIALECT");
        // Earlier routing migrations had no SINGLE unique key. Refuse ambiguous
        // directed history rather than silently exempting, merging or deleting it.
        try(var s=c.createStatement();var r=s.executeQuery("SELECT m.work_item_id FROM ai_team_call m JOIN ai_team_work_item w ON w.id=m.work_item_id WHERE w.routing_version IN (1,2,3) AND m.call_kind='MODEL' AND m.model_phase='SINGLE' GROUP BY m.work_item_id HAVING COUNT(*)>1")) {
            if(r.next())throw failure("SINGLE_MODEL_EXISTING_DUPLICATE");
        }
        sql(c,"CREATE TABLE ai_team_model_budget(root_work_item_id varchar(64) NOT NULL PRIMARY KEY,max_calls bigint NOT NULL,max_tokens bigint NOT NULL,"
                +" CONSTRAINT fk_model_budget_work FOREIGN KEY(root_work_item_id) REFERENCES ai_team_work_item(id),"
                +" CONSTRAINT ck_model_budget CHECK(max_calls BETWEEN 1 AND 32 AND max_tokens>0))");
        sql(c,"CREATE TABLE ai_team_delegation(tool_call_id varchar(64) NOT NULL PRIMARY KEY,parent_call_id varchar(64) NOT NULL,parent_work_item_id varchar(64) NOT NULL,"
                +" budget_root_work_item_id varchar(64) NOT NULL,child_work_item_id varchar(64) NOT NULL,session_id varchar(64) NOT NULL,topic_id varchar(64) NOT NULL,"
                +" participant_id varchar(64) NOT NULL,agent_identity_id varchar(64) NOT NULL,source_message_id bigint NOT NULL,root_cancellation_generation bigint NOT NULL,"
                +" reserved_tokens bigint NOT NULL,intent_digest varchar(64) NOT NULL,CONSTRAINT uk_team_delegation_work UNIQUE(child_work_item_id),"
                +" CONSTRAINT fk_delegation_tool FOREIGN KEY(tool_call_id) REFERENCES ai_team_tool_call(id),"
                +" CONSTRAINT fk_delegation_call FOREIGN KEY(session_id,parent_call_id) REFERENCES ai_team_call(session_id,id),"
                +" CONSTRAINT fk_delegation_parent FOREIGN KEY(session_id,topic_id,parent_work_item_id) REFERENCES ai_team_work_item(session_id,topic_id,id),"
                +" CONSTRAINT fk_delegation_budget FOREIGN KEY(budget_root_work_item_id) REFERENCES ai_team_model_budget(root_work_item_id),"
                +" CONSTRAINT fk_delegation_seat FOREIGN KEY(session_id,participant_id,agent_identity_id) REFERENCES ai_team_participant(session_id,id,agent_identity_id),"
                +" CONSTRAINT fk_delegation_source FOREIGN KEY(session_id,source_message_id) REFERENCES ai_chat_message(session_id,id),"
                +" CONSTRAINT ck_team_delegation CHECK(root_cancellation_generation>=0 AND reserved_tokens>=0))");
        String old=clause(c,h2,"ck_team_work_shape_directed");
        String single=previous(V1_2_8_1__agent_team_consultation_guards.class,"workCheck");
        single=single.substring(0,single.indexOf(" OR (execution_plan='ONE_ROUND_TWO_EXPERTS'"))
                .replace("scope_schema_version=1","scope_schema_version IN (1,2)")
                .replace("max_tokens>0","max_tokens>0");
        sql(c,"ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_work_shape_delegation CHECK(("+old+") OR (routing_version=3 AND "+single+"))");
        sql(c,"ALTER TABLE ai_team_work_item DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_work_shape_directed");
        sql(c,"ALTER TABLE ai_team_work_item ADD CONSTRAINT ck_team_routing_version_delegation CHECK((routing_version IN (0,2) AND routing_plan_id IS NULL) OR"
                +" (routing_version=1 AND routing_plan_id IS NOT NULL AND execution_plan='SINGLE_MODEL' AND max_model_calls=1 AND max_calls=1 AND max_children=0 AND parent_work_item_id IS NULL) OR"
                +" (routing_version=3 AND routing_plan_id IS NULL AND execution_plan='SINGLE_MODEL' AND max_model_calls=1 AND max_calls=1 AND max_tool_calls=0 AND parent_work_item_id IS NULL))");
        sql(c,"ALTER TABLE ai_team_work_item DROP "+(h2?"CONSTRAINT ":"CHECK ")+"ck_team_routing_version");
        installSingleModelGuard(c,h2);
        for(String table:List.of("ai_team_work_item","ai_team_model_input","ai_team_call")) {
            if(h2) {sql(c,"DROP TRIGGER trg_directed_"+table);trigger(c,table,"INSERT, UPDATE"+(table.equals("ai_team_model_input")?", DELETE":""));}
            else for(String event:List.of("insert","update"))sql(c,"DROP TRIGGER trg_b4_"+table+"_"+event);
        }
        if(!h2)for(String statement:mysqlStatements())sql(c,statement);
        for(String table:List.of("ai_team_model_budget","ai_team_delegation")) {
            if(h2)trigger(c,table,"INSERT, UPDATE, DELETE");
            else {
                sql(c,"CREATE TRIGGER trg_delegation_"+table+"_insert BEFORE INSERT ON "+table+" FOR EACH ROW BEGIN IF NOT EXISTS ("+relation(table,"NEW",false)+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DELEGATION_RELATION'; END IF; END");
                for(String event:List.of("UPDATE","DELETE"))sql(c,"CREATE TRIGGER trg_delegation_"+table+"_"+event.toLowerCase(Locale.ROOT)+" BEFORE "+event+" ON "+table+" FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DELEGATION_IMMUTABLE'");
            }
        }
    }
    /** Routing-zero history retains protocol zero, including B2 input snapshots.
     * Existing directed calls already belong to the single-admission protocol. */
    private static void installSingleModelGuard(Connection c,boolean h2)throws SQLException {
        sql(c,"ALTER TABLE ai_team_call ADD COLUMN single_model_guard integer NOT NULL DEFAULT 0");
        sql(c,"UPDATE ai_team_call SET single_model_guard=1 WHERE EXISTS(SELECT 1 FROM ai_team_work_item w WHERE w.id=ai_team_call.work_item_id AND w.routing_version IN (1,2,3))");
        sql(c,"ALTER TABLE ai_team_call ADD CONSTRAINT ck_team_single_model_guard CHECK(single_model_guard IN (0,1))");
        sql(c,"ALTER TABLE ai_team_call ADD COLUMN single_model_work_id varchar(64) GENERATED ALWAYS AS (CASE WHEN single_model_guard=1 AND model_phase='SINGLE' AND call_kind='MODEL' THEN work_item_id ELSE NULL END)");
        sql(c,"ALTER TABLE ai_team_call ADD CONSTRAINT uk_team_single_model_work UNIQUE(single_model_work_id)");
        if(h2) {
            String source="org.h2.api.Trigger create(){return new org.h2.api.Trigger(){public void fire(java.sql.Connection c,Object[] o,Object[] n)throws java.sql.SQLException{"+V1_2_17__agent_team_delegation.class.getName()+".checkSingleModelGuard(c,o,n);}};}";
            sql(c,"CREATE TRIGGER trg_single_model_guard BEFORE INSERT, UPDATE ON ai_team_call FOR EACH ROW AS '"+source.replace("'","''")+"'");
        } else {
            // MySQL computes generated columns from the base values after BEFORE triggers.
            sql(c,"CREATE TRIGGER trg_single_model_guard_insert BEFORE INSERT ON ai_team_call FOR EACH ROW SET NEW.single_model_guard=CASE WHEN EXISTS(SELECT 1 FROM ai_team_work_item w WHERE w.id=NEW.work_item_id AND w.routing_version IN (1,2,3)) THEN 1 ELSE 0 END");
            String frozen=String.join(" OR ",List.of("single_model_guard","work_item_id","call_kind","model_phase").stream().map(k->"NOT(CAST(OLD."+k+" AS BINARY)<=>CAST(NEW."+k+" AS BINARY))").toList());
            sql(c,"CREATE TRIGGER trg_single_model_guard_update BEFORE UPDATE ON ai_team_call FOR EACH ROW BEGIN IF "+frozen+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='SINGLE_MODEL_GUARD_IMMUTABLE'; END IF; END");
        }
    }
    public static void checkSingleModelGuard(Connection c,Object[] old,Object[] next)throws SQLException {
        var idx=new HashMap<String,Integer>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM ai_team_call WHERE 1=0")) {
            var md=r.getMetaData();for(int i=1;i<=md.getColumnCount();i++)idx.put(md.getColumnName(i).toLowerCase(Locale.ROOT),i-1);
        }
        if(old!=null) {
            for(String col:List.of("single_model_guard","work_item_id","call_kind","model_phase"))
                if(!Objects.equals(old[idx.get(col)],next[idx.get(col)]))throw failure("SINGLE_MODEL_GUARD_IMMUTABLE");
            return;
        }
        try(var p=c.prepareStatement("SELECT routing_version FROM ai_team_work_item WHERE id=?")) {
            p.setObject(1,next[idx.get("work_item_id")]);try(var r=p.executeQuery()) {
                next[idx.get("single_model_guard")]=r.next()&&Set.of(1,2,3).contains(r.getInt(1))?1:0;
            }
        }
        // H2 reconverts a row changed by BEFORE triggers, recalculating generated columns.
    }
    public static List<String> mysqlStatements() {
        var out=new ArrayList<String>();
        for(String old:V1_2_13__agent_team_directed_routing.mysqlReplacementStatements()) {
            String table=List.of("ai_team_work_item","ai_team_model_input","ai_team_call").stream().filter(t->old.startsWith("CREATE TRIGGER trg_b4_"+t+"_")).findFirst().orElseThrow();
            boolean update=old.contains("_update BEFORE UPDATE");int at=old.indexOf(" FOR EACH ROW ")+" FOR EACH ROW ".length();
            String branch="IF NOT EXISTS ("+relation(table,"NEW",false)+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DELEGATION_RELATION'; END IF; ";
            if(update && table.equals("ai_team_work_item"))branch="IF NOT (OLD.routing_version <=> NEW.routing_version) OR NOT (OLD.routing_plan_id <=> NEW.routing_plan_id) OR NOT (CAST(OLD.execution_owner_id AS BINARY) <=> CAST(NEW.execution_owner_id AS BINARY)) OR NOT (CAST(OLD.coordinator_participant_id AS BINARY) <=> CAST(NEW.coordinator_participant_id AS BINARY)) OR NOT (OLD.scope_membership_revision <=> NEW.scope_membership_revision) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='DELEGATION_IMMUTABLE'; END IF; IF NEW.cancellation_generation<OLD.cancellation_generation THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='B3_CANCELLATION_GENERATION'; END IF; ";
            if(update && table.equals("ai_team_model_input"))branch="SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_INPUT_IMMUTABLE'; ";
            if(update && table.equals("ai_team_call"))branch="IF NOT (OLD.status <=> NEW.status) THEN "+branch+" END IF; ";
            String version=table.equals("ai_team_work_item")?"NEW.routing_version=3":"EXISTS (SELECT 1 FROM ai_team_work_item w WHERE w.id=NEW.work_item_id AND w.routing_version=3)";
            out.add(old.substring(0,at)+"BEGIN IF "+version+" THEN "+branch+" ELSE "+old.substring(at)+"; END IF; END");
        }
        return List.copyOf(out);
    }
    private static String relation(String table,String n,boolean h2) {
        String utc=V1_2_8_1__agent_team_consultation_guards.utcNowSql(h2);
        return switch(table) {
            case "ai_team_model_budget" -> "SELECT 1 FROM ai_team_work_item w WHERE w.id="+n+".root_work_item_id AND w.routing_version IN (1,2) AND w.state='QUEUED' AND w.active_run_id IS NULL AND NOT EXISTS (SELECT 1 FROM ai_team_call c WHERE c.work_item_id=w.id)";
            case "ai_team_delegation" -> "SELECT 1 FROM ai_team_tool_call tool JOIN ai_team_call model ON model.id=tool.parent_call_id JOIN ai_team_work_item p ON p.id=model.work_item_id"
                +" JOIN ai_team_participant seat ON seat.id="+n+".participant_id JOIN ai_team_model_input input ON input.id=model.model_input_id WHERE tool.id="+n+".tool_call_id AND tool.state='STARTED'"
                +" AND tool.tool_name IN ('delegateTask','deepAnalysis','scriptSafetyReview') AND model.id="+n+".parent_call_id AND model.call_kind='MODEL' AND model.status='RUNNING'"
                +" AND p.id="+n+".parent_work_item_id AND p.routing_version=2 AND p.state='RUNNING' AND p.fence_token=model.admission_fence AND p.active_run_id=model.run_id"
                +" AND p.lease_expires_at>"+utc+" AND p.deadline_at>"+utc+" AND p.cancellation_generation="+n+".root_cancellation_generation"
                +" AND p.session_id="+n+".session_id AND p.topic_id="+n+".topic_id AND tool.budget_root_work_item_id="+n+".budget_root_work_item_id"
                +" AND input.source_message_id="+n+".source_message_id AND seat.session_id=p.session_id AND seat.agent_identity_id="+n+".agent_identity_id"
                +" AND seat.state='ACTIVE' AND seat.kind='AGENT' AND (p.routing_version=2 OR EXISTS (SELECT 1 FROM ai_team_routing_target selected WHERE selected.plan_id=p.routing_plan_id AND selected.participant_id=seat.id AND selected.work_item_id IS NOT NULL))";
            case "ai_team_work_item" -> "SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item p ON p.id=d.parent_work_item_id WHERE d.child_work_item_id="+n+".id"
                +" AND d.session_id="+n+".session_id AND d.topic_id="+n+".topic_id AND d.participant_id="+n+".recipient_participant_id AND d.participant_id="+n+".execution_owner_id"
                +" AND p.initiator_user_id="+n+".initiator_user_id AND p.deadline_at="+n+".deadline_at AND p.scope_digest="+n+".scope_digest"
                +" AND p.scope_schema_version="+n+".scope_schema_version AND p.coordinator_participant_id="+n+".coordinator_participant_id"
                +" AND (p.binding_resource_agent_id="+n+".binding_resource_agent_id OR (p.binding_resource_agent_id IS NULL AND "+n+".binding_resource_agent_id IS NULL))"
                +" AND (p.scope_membership_revision="+n+".scope_membership_revision OR (p.scope_membership_revision IS NULL AND "+n+".scope_membership_revision IS NULL))"
                +" AND p.scope_captured_at="+n+".scope_captured_at AND p.budget_mode="+n+".budget_mode"
                +" AND ((p.budget_mode='STRICT' AND d.reserved_tokens="+n+".max_tokens) OR (p.budget_mode='ACTUAL_USAGE' AND d.reserved_tokens=0))"
                +" AND ((p.binding_resource_agent_id IS NULL AND p.scope_snapshot_json="+n+".scope_snapshot_json) OR "
                +(h2?" p.binding_resource_agent_id IS NOT NULL)":" (p.binding_resource_agent_id IS NOT NULL AND JSON_UNQUOTE(JSON_EXTRACT("+n+".scope_snapshot_json,'$.snapshot.root.workItemId'))=p.root_work_item_id"
                +" AND JSON_UNQUOTE(JSON_EXTRACT("+n+".scope_snapshot_json,'$.snapshot.work.workItemId'))="+n+".id"
                +" AND JSON_UNQUOTE(JSON_EXTRACT("+n+".scope_snapshot_json,'$.snapshot.parentSnapshotId'))=p.scope_snapshot_id))");
            case "ai_team_model_input" -> "SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item w ON w.id=d.child_work_item_id JOIN ai_chat_message m ON m.id=d.source_message_id"
                +" WHERE w.id="+n+".work_item_id AND d.source_message_id="+n+".source_message_id AND m.message_seq="+n+".message_cutoff_seq"
                +" AND d.participant_id="+n+".speaker_participant_id AND d.agent_identity_id="+n+".speaker_agent_identity_id AND w.session_id="+n+".session_id AND w.topic_id="+n+".topic_id"
                +" AND w.state='QUEUED' AND w.active_run_id IS NULL AND "+n+".model_phase='SINGLE' AND "+n+".input_schema_version=1";
            case "ai_team_call" -> "SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item w ON w.id=d.child_work_item_id JOIN ai_team_model_input input ON input.id="+n+".model_input_id"
                +" WHERE w.id="+n+".work_item_id AND "+n+".call_kind='MODEL' AND "+n+".model_phase='SINGLE' AND "+n+".parent_call_id IS NULL"
                +" AND "+n+".speaker_participant_id=d.participant_id AND "+n+".speaker_agent_identity_id=d.agent_identity_id AND input.work_item_id=w.id AND input.input_digest="+n+".request_digest";
            default -> throw new IllegalArgumentException(table);
        };
    }
    public static void check(Connection c,String table,Object[] old,Object[] next)throws SQLException {
        var idx=new TreeMap<String,Integer>();var types=new HashMap<String,String>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")){var md=r.getMetaData();for(int i=1;i<=md.getColumnCount();i++){String k=md.getColumnName(i).toLowerCase(Locale.ROOT);idx.put(k,i-1);types.put(k,switch(md.getColumnType(i)){case Types.INTEGER->"INTEGER";case Types.BIGINT->"BIGINT";case Types.TIMESTAMP->"TIMESTAMP";default->"VARCHAR";});}}
        if(table.equals("ai_team_model_budget")||table.equals("ai_team_delegation")){if(old!=null)throw failure("DELEGATION_IMMUTABLE");}
        else {
            boolean delegated;
            Object[] row=next==null?old:next;
            if(table.equals("ai_team_work_item"))delegated=Integer.valueOf(3).equals(row[idx.get("routing_version")]);
            else try(var p=c.prepareStatement("SELECT routing_version FROM ai_team_work_item WHERE id=?")){p.setObject(1,row[idx.get("work_item_id")]);try(var r=p.executeQuery()){delegated=r.next()&&r.getInt(1)==3;}}
            if(!delegated){V1_2_13__agent_team_directed_routing.check(c,table,old,next);return;}
            if(table.equals("ai_team_work_item") && old==null && next[idx.get("binding_resource_agent_id")]!=null) {
                try(var p=c.prepareStatement("SELECT parent.scope_snapshot_json FROM ai_team_delegation d JOIN ai_team_work_item parent ON parent.id=d.parent_work_item_id WHERE d.child_work_item_id=?")) {
                    p.setObject(1,next[idx.get("id")]);try(var r=p.executeQuery()) {
                        if(!r.next())throw failure("DELEGATION_SCOPE_RELATION");
                        try {
                            var mapper=new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
                            var parent=mapper.readValue(r.getString(1),com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec.BoundDocument.class);
                            var child=mapper.readValue((String)next[idx.get("scope_snapshot_json")],com.easyshell.server.ai.team.runtime.facts.RuntimeBoundModelScopeCodec.BoundDocument.class);
                            child.snapshot().requireFullInheritance(parent.snapshot());
                            if(!parent.capture().equals(child.capture()) || !child.snapshot().work().workItemId().equals(next[idx.get("id")]))throw failure("DELEGATION_SCOPE_RELATION");
                        }catch(Exception invalid){throw failure("DELEGATION_SCOPE_RELATION");}
                    }
                }
            }
            if(old!=null){
                if(table.equals("ai_team_model_input"))throw failure("MODEL_INPUT_IMMUTABLE");
                if(table.equals("ai_team_work_item")){
                    V1_2_8_1__agent_team_consultation_guards.check(c,table,old,next);
                    for(String col:List.of("routing_version","routing_plan_id","execution_owner_id","coordinator_participant_id","scope_membership_revision"))if(!Objects.equals(old[idx.get(col)],next[idx.get(col)]))throw failure("DELEGATION_IMMUTABLE");return;
                }
                if(Objects.equals(old[idx.get("status")],next[idx.get("status")]))return;
            }
        }
        var cols=new ArrayList<>(idx.keySet());String row="(SELECT "+String.join(",",cols.stream().map(k->"CAST(? AS "+types.get(k)+") AS "+k).toList())+") n";
        try(var p=c.prepareStatement("SELECT COUNT(*) FROM "+row+" WHERE EXISTS ("+relation(table,"n",true)+")")){for(int i=0;i<cols.size();i++)p.setObject(i+1,next[idx.get(cols.get(i))]);try(var r=p.executeQuery()){r.next();if(r.getInt(1)!=1)throw failure("DELEGATION_RELATION");}}
    }
    private void trigger(Connection c,String table,String events)throws SQLException {String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,\""+table+"\",o,n); } }; }";sql(c,"CREATE TRIGGER trg_delegation_"+table+" BEFORE "+events+" ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");}
    private static String previous(Class<?> type,String name)throws Exception{var m=type.getDeclaredMethod(name);m.setAccessible(true);return (String)m.invoke(null);}
    private static String clause(Connection c,boolean h2,String name)throws SQLException{try(var p=c.prepareStatement(h2?"SELECT CHECK_CLAUSE FROM INFORMATION_SCHEMA.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=CURRENT_SCHEMA AND LOWER(CONSTRAINT_NAME)=?":"SELECT CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_NAME=?")){p.setString(1,name);try(var r=p.executeQuery()){if(!r.next())throw failure("DELEGATION_PREVIOUS_CHECK");return V1_2_13__agent_team_directed_routing.executableClause(r.getString(1),h2);}}}
    private static SQLException failure(String s){return new SQLException(s,"45000");}
    private static void sql(Connection c,String s)throws SQLException{try(var st=c.createStatement()){st.execute(s);}}
}
