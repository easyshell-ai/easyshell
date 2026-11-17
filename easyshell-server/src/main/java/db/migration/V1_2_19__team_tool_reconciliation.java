package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import java.sql.*;
import java.util.*;

/** Append-only reconciliation evidence. INSERT owns the atomic three-level settlement. */
public class V1_2_19__team_tool_reconciliation extends BaseJavaMigration {
    @Override public void migrate(Context context) throws Exception {
        var c=context.getConnection();boolean h2="H2".equals(c.getMetaData().getDatabaseProductName());
        if(!h2 && !"MySQL".equals(c.getMetaData().getDatabaseProductName())) throw error("TOOL_DIALECT_UNSUPPORTED");
        sql(c,"CREATE TABLE ai_team_tool_reconciliation (tool_call_id VARCHAR(64) PRIMARY KEY,parent_call_id VARCHAR(64) NOT NULL,outcome VARCHAR(16) NOT NULL,evidence_type VARCHAR(32) NOT NULL,evidence_id VARCHAR(128) NOT NULL,result_text TEXT NULL,task_id VARCHAR(64) NULL,created_at DATETIME(6) NOT NULL,FOREIGN KEY(tool_call_id) REFERENCES ai_team_tool_call(id),FOREIGN KEY(parent_call_id) REFERENCES ai_team_call(id),FOREIGN KEY(task_id) REFERENCES task(id),CHECK(outcome IN ('SUCCEEDED','FAILED')),CHECK(evidence_type IN ('TASK_ACCEPTED','DELEGATION_ACCEPTED','PROVISION_ACCEPTED')))");
        if(h2) {
            String source="org.h2.api.Trigger create() { return new org.h2.api.Trigger() { public void fire(java.sql.Connection c,Object[] o,Object[] n) throws java.sql.SQLException { "+getClass().getName()+".check(c,o,n); } }; }";
            sql(c,"CREATE TRIGGER trg_team_tool_reconciliation BEFORE INSERT, UPDATE, DELETE ON ai_team_tool_reconciliation FOR EACH ROW AS '"+source.replace("'","''")+"'");
        } else {
            sql(c,"CREATE TRIGGER trg_team_tool_reconciliation_update BEFORE UPDATE ON ai_team_tool_reconciliation FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_EVIDENCE_IMMUTABLE'");
            sql(c,"CREATE TRIGGER trg_team_tool_reconciliation_delete BEFORE DELETE ON ai_team_tool_reconciliation FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_EVIDENCE_IMMUTABLE'");
            String body="IF CAST(NEW.outcome AS BINARY) NOT IN (CAST('SUCCEEDED' AS BINARY),CAST('FAILED' AS BINARY)) OR CAST(NEW.evidence_type AS BINARY) NOT IN (CAST('TASK_ACCEPTED' AS BINARY),CAST('DELEGATION_ACCEPTED' AS BINARY),CAST('PROVISION_ACCEPTED' AS BINARY)) OR NOT EXISTS ("+relation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_EVIDENCE_INVALID'; END IF; ";
            body+="SET NEW.result_text=CASE WHEN NEW.evidence_type='TASK_ACCEPTED' THEN '{\"status\":\"DISPATCHED\"}' WHEN NEW.evidence_type='DELEGATION_ACCEPTED' THEN '{\"status\":\"DELEGATION_VERIFIED\"}' ELSE '{\"status\":\"PROVISION_REQUEST_VERIFIED\"}' END; ";
            for(var target:targets()) body+="UPDATE "+target[0]+" SET reserved_calls=reserved_calls-1,consumed_calls=consumed_calls+1 WHERE "+target[1]+"=(SELECT "+target[2]+" FROM ai_team_tool_call WHERE id=NEW.tool_call_id) AND reserved_calls>0; IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TOOL_BUDGET_RELATION'; END IF; ";
            sql(c,"CREATE TRIGGER trg_team_tool_reconciliation_insert BEFORE INSERT ON ai_team_tool_reconciliation FOR EACH ROW BEGIN "+body+" END");
        }
    }
    private static List<String[]> targets() { return List.of(new String[]{"ai_team_tool_budget","root_work_item_id","budget_root_work_item_id"},new String[]{"ai_team_tool_work_usage","work_item_id","work_item_id"},new String[]{"ai_team_tool_model_usage","parent_call_id","parent_call_id"}); }
    private static String relation(String n) {
        String task="("+n+".evidence_type='TASK_ACCEPTED' AND "+n+".outcome='SUCCEEDED' AND "+n+".task_id="+n+".evidence_id AND EXISTS (SELECT 1 FROM task t JOIN ai_team_work_item w ON w.id=x.work_item_id WHERE t.id="+n+".task_id AND t.created_by=w.initiator_user_id AND (x.task_id=t.id OR EXISTS (SELECT 1 FROM dispatch_confirmation dc WHERE dc.pending_task_id=x.confirmation_task_id AND dc.dispatched_task_id=t.id AND dc.status='approved' AND dc.signature_version=2 AND dc.consumed_at IS NOT NULL AND dc.consumed_at<=dc.expires_at AND dc.submitted_by=w.initiator_user_id AND dc.decided_by=w.initiator_user_id AND dc.provenance_json=t.provenance_json AND dc.final_script=t.script_content AND dc.script_type=t.script_type AND dc.timeout_seconds=t.timeout_seconds))))";
        String delegation="("+n+".evidence_type='DELEGATION_ACCEPTED' AND "+n+".task_id IS NULL AND EXISTS (SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item child ON child.id=d.child_work_item_id JOIN ai_team_work_item pw ON pw.id=x.work_item_id WHERE d.tool_call_id=x.id AND d.parent_call_id=x.parent_call_id AND d.parent_work_item_id=x.work_item_id AND d.session_id=x.session_id AND d.topic_id=x.topic_id AND child.session_id=x.session_id AND child.topic_id=x.topic_id AND child.initiator_user_id=pw.initiator_user_id AND d.child_work_item_id="+n+".evidence_id AND child.routing_version=3 AND (("+n+".outcome='SUCCEEDED' AND (child.state IN ('QUEUED','RUNNING') OR (child.state='FINISHED' AND child.outcome='COMPLETED'))) OR ("+n+".outcome='FAILED' AND child.state='FINISHED' AND child.outcome IS NOT NULL AND child.outcome NOT IN ('COMPLETED','UNKNOWN')))))";
        String provision=" OR ("+n+".evidence_type='PROVISION_ACCEPTED' AND "+n+".outcome='SUCCEEDED' AND "+n+".task_id IS NULL AND EXISTS (SELECT 1 FROM ai_team_tool_provision_ref v JOIN ai_team_work_item w ON w.id=x.work_item_id WHERE v.parent_call_id=x.parent_call_id AND v.tool_call_id=x.id AND v.submitted_by=w.initiator_user_id AND ((x.tool_name='addHost' AND v.operation='INSTALL' AND v.provision_attempt_id="+n+".evidence_id AND EXISTS (SELECT 1 FROM host_provision_attempt a WHERE a.id=v.provision_attempt_id AND a.credential_id=v.credential_id AND a.initiated_by=v.submitted_by AND a.operation='INSTALL')) OR (x.tool_name='removeHost' AND v.operation='UNINSTALL' AND v.provision_confirmation_id="+n+".evidence_id AND EXISTS (SELECT 1 FROM host_provision_confirmation f WHERE f.id=v.provision_confirmation_id AND f.credential_id=v.credential_id AND f.actor_id=v.submitted_by AND f.operation='UNINSTALL')))))";
        return "SELECT 1 FROM ai_team_tool_call x JOIN ai_team_call p ON p.id=x.parent_call_id AND p.work_item_id=x.work_item_id AND p.session_id=x.session_id AND p.topic_id=x.topic_id AND p.run_id=x.run_id AND p.call_kind='MODEL' WHERE x.id="+n+".tool_call_id AND x.parent_call_id="+n+".parent_call_id AND x.state='UNKNOWN' AND ("+task+" OR "+delegation+provision+")";
    }
    public static void check(Connection c,Object[] old,Object[] next) throws SQLException {
        if(old!=null || next==null) throw error("TOOL_EVIDENCE_IMMUTABLE");
        String id=Objects.toString(next[0],null),parent=Objects.toString(next[1],null),outcome=Objects.toString(next[2],null);
        if(!List.of("SUCCEEDED","FAILED").contains(outcome) || !List.of("TASK_ACCEPTED","DELEGATION_ACCEPTED","PROVISION_ACCEPTED").contains(Objects.toString(next[3],""))) throw error("TOOL_EVIDENCE_INVALID");
        String row="(SELECT CAST(? AS VARCHAR) tool_call_id,CAST(? AS VARCHAR) parent_call_id,CAST(? AS VARCHAR) outcome,CAST(? AS VARCHAR) evidence_type,CAST(? AS VARCHAR) evidence_id,CAST(? AS VARCHAR) task_id) n";
        try(var p=c.prepareStatement("SELECT count(*) FROM "+row+" WHERE EXISTS ("+relation("n")+")")) {
            p.setString(1,id);p.setString(2,parent);p.setString(3,outcome);p.setObject(4,next[3]);p.setObject(5,next[4]);p.setObject(6,next[6]);
            try(var r=p.executeQuery()) {r.next();if(r.getInt(1)!=1) throw error("TOOL_EVIDENCE_INVALID");}
        }
        next[5]=switch(Objects.toString(next[3])) {case "TASK_ACCEPTED" -> "{\"status\":\"DISPATCHED\"}";case "DELEGATION_ACCEPTED" -> "{\"status\":\"DELEGATION_VERIFIED\"}";default -> "{\"status\":\"PROVISION_REQUEST_VERIFIED\"}";};
        for(var target:targets()) try(var p=c.prepareStatement("UPDATE "+target[0]+" SET reserved_calls=reserved_calls-1,consumed_calls=consumed_calls+1 WHERE "+target[1]+"=(SELECT "+target[2]+" FROM ai_team_tool_call WHERE id=?) AND reserved_calls>0")) {
            p.setString(1,id);if(p.executeUpdate()!=1) throw error("TOOL_BUDGET_RELATION");
        }
    }
    private static void sql(Connection c,String sql) throws SQLException {try(var s=c.createStatement()){s.execute(sql);}}
    private static SQLException error(String message) {return new SQLException(message,"45000");}
}
