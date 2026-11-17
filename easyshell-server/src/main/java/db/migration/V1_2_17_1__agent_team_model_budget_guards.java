package db.migration;

import org.flywaydb.core.api.migration.*;
import java.sql.*;
import java.util.*;

/** One durable slot per MODEL admission or queued delegation. Database owns reservation;
 * Java availability is only a preflight. Delegated MODEL consumes its existing slot once. */
public class V1_2_17_1__agent_team_model_budget_guards extends BaseJavaMigration {
    @Override public void migrate(Context context)throws Exception {
        Connection c=context.getConnection();boolean h2=c.getMetaData().getDatabaseProductName().equals("H2");
        if(!h2 && !c.getMetaData().getDatabaseProductName().equals("MySQL"))throw error("MODEL_SLOT_DIALECT");
        sql(c,"CREATE TABLE ai_team_model_slot(id varchar(160) NOT NULL PRIMARY KEY,budget_root_work_item_id varchar(64) NOT NULL,work_item_id varchar(64) NOT NULL,delegation_tool_call_id varchar(64) NULL,model_call_id varchar(64) NULL,reserved_tokens bigint NOT NULL,budget_mode varchar(16) NOT NULL,settled boolean NOT NULL DEFAULT FALSE,generation bigint NOT NULL DEFAULT 0,"
                +"CONSTRAINT uk_model_slot_delegation UNIQUE(delegation_tool_call_id),CONSTRAINT uk_model_slot_call UNIQUE(model_call_id),"
                +"CONSTRAINT fk_model_slot_budget FOREIGN KEY(budget_root_work_item_id) REFERENCES ai_team_model_budget(root_work_item_id),"
                +"CONSTRAINT fk_model_slot_delegation FOREIGN KEY(delegation_tool_call_id) REFERENCES ai_team_delegation(tool_call_id),"
                +"CONSTRAINT fk_model_slot_call FOREIGN KEY(model_call_id) REFERENCES ai_team_call(id),"
                +"CONSTRAINT ck_model_slot CHECK(reserved_tokens>=0 AND budget_mode IN ('STRICT','ACTUAL_USAGE') AND (budget_mode<>'ACTUAL_USAGE' OR reserved_tokens=0) AND (delegation_tool_call_id IS NOT NULL OR model_call_id IS NOT NULL)))");
        // Existing valid rows keep their reservations. Never erase UNKNOWN or invent free calls.
        sql(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,model_call_id,reserved_tokens,budget_mode) SELECT CONCAT('delegation:',d.tool_call_id),d.budget_root_work_item_id,d.child_work_item_id,d.tool_call_id,NULL,d.reserved_tokens,p.budget_mode FROM ai_team_delegation d JOIN ai_team_work_item p ON p.id=d.parent_work_item_id");
        sql(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,model_call_id,reserved_tokens,budget_mode,settled) SELECT CONCAT('model:',m.id),"+root("w")+",w.id,NULL,m.id,CASE WHEN w.budget_mode='ACTUAL_USAGE' THEN 0 WHEN m.settlement_state='SETTLED' THEN m.settled_tokens ELSE m.reserved_tokens END,w.budget_mode,m.settlement_state='SETTLED' FROM ai_team_call m JOIN ai_team_work_item w ON w.id=m.work_item_id WHERE m.call_kind='MODEL' AND w.routing_version IN (1,2) AND EXISTS(SELECT 1 FROM ai_team_model_budget b WHERE b.root_work_item_id="+root("w")+")");
        sql(c,"UPDATE ai_team_model_slot SET model_call_id=(SELECT m.id FROM ai_team_call m WHERE m.work_item_id=ai_team_model_slot.work_item_id AND m.call_kind='MODEL'),reserved_tokens=(SELECT CASE WHEN ai_team_model_slot.budget_mode='ACTUAL_USAGE' THEN 0 WHEN m.settlement_state='SETTLED' THEN m.settled_tokens ELSE m.reserved_tokens END FROM ai_team_call m WHERE m.work_item_id=ai_team_model_slot.work_item_id AND m.call_kind='MODEL') WHERE delegation_tool_call_id IS NOT NULL AND EXISTS(SELECT 1 FROM ai_team_call m WHERE m.work_item_id=ai_team_model_slot.work_item_id AND m.call_kind='MODEL')");
        sql(c,"UPDATE ai_team_model_slot SET settled=TRUE WHERE model_call_id IS NOT NULL AND EXISTS(SELECT 1 FROM ai_team_call m WHERE m.id=ai_team_model_slot.model_call_id AND m.settlement_state='SETTLED')");
        // Historical token totals cannot reconstruct admission order: late usage
        // revisions may create debt even below each call's original reservation.
        // Preserve all recorded charges; the next admission checks current debt.
        try(var s=c.createStatement();var r=s.executeQuery("SELECT b.root_work_item_id FROM ai_team_model_budget b JOIN ai_team_model_slot s ON s.budget_root_work_item_id=b.root_work_item_id GROUP BY b.root_work_item_id,b.max_calls HAVING COUNT(*)>b.max_calls")){if(r.next())throw error("MODEL_EXISTING_BUDGET_EXCEEDED");}
        // A locking read of the table being mutated is not portable to MySQL triggers.
        // Keep an exact, guarded mirror instead: current reads see committed charges even
        // when the caller established an older REPEATABLE READ snapshot before admission.
        sql(c,"CREATE TABLE ai_team_model_charge(slot_id varchar(160) NOT NULL PRIMARY KEY,budget_root_work_item_id varchar(64) NOT NULL,reserved_tokens bigint NOT NULL,generation bigint NOT NULL,CONSTRAINT fk_model_charge_slot FOREIGN KEY(slot_id) REFERENCES ai_team_model_slot(id),CONSTRAINT ck_model_charge CHECK(reserved_tokens>=0 AND generation>=0))");
        sql(c,"CREATE INDEX ix_model_charge_root ON ai_team_model_charge(budget_root_work_item_id)");
        sql(c,"INSERT INTO ai_team_model_charge SELECT id,budget_root_work_item_id,reserved_tokens,generation FROM ai_team_model_slot");
        if(h2) {
            trigger(c,"slot","ai_team_model_slot","BEFORE INSERT, UPDATE, DELETE");
            trigger(c,"charge","ai_team_model_charge","BEFORE INSERT, UPDATE, DELETE");
            trigger(c,"mirror","ai_team_model_slot","AFTER INSERT, UPDATE");
            trigger(c,"delegation","ai_team_delegation","AFTER INSERT");
            trigger(c,"work","ai_team_work_item","BEFORE INSERT, UPDATE");
            trigger(c,"call","ai_team_call","AFTER INSERT, UPDATE");
        } else {
            sql(c,"CREATE TRIGGER trg_model_slot_insert BEFORE INSERT ON ai_team_model_slot FOR EACH ROW BEGIN DECLARE cap BIGINT; DECLARE token_cap BIGINT; DECLARE used_calls BIGINT; DECLARE used_tokens BIGINT; DECLARE mode_value VARCHAR(16); SELECT b.max_calls,b.max_tokens INTO cap,token_cap FROM ai_team_model_budget b WHERE b.root_work_item_id=NEW.budget_root_work_item_id FOR UPDATE; SELECT w.budget_mode INTO mode_value FROM ai_team_work_item w WHERE w.id=NEW.budget_root_work_item_id; SELECT COUNT(*),COALESCE(SUM(reserved_tokens),0) INTO used_calls,used_tokens FROM ai_team_model_charge WHERE budget_root_work_item_id=NEW.budget_root_work_item_id FOR UPDATE; IF cap IS NULL OR CAST(mode_value AS BINARY)<>CAST(NEW.budget_mode AS BINARY) OR used_calls>=cap OR (mode_value='STRICT' AND (NEW.reserved_tokens>token_cap-used_tokens OR EXISTS(SELECT 1 FROM ai_team_call m WHERE m.id=NEW.model_call_id AND m.reserved_tokens>token_cap-used_tokens))) OR NOT EXISTS ("+slotRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_SLOT_BUDGET'; END IF; END");
            sql(c,"CREATE TRIGGER trg_model_slot_update BEFORE UPDATE ON ai_team_model_slot FOR EACH ROW BEGIN IF NOT(CAST(OLD.id AS BINARY)<=>CAST(NEW.id AS BINARY)) OR NOT(CAST(OLD.work_item_id AS BINARY)<=>CAST(NEW.work_item_id AS BINARY)) OR NOT(CAST(OLD.budget_root_work_item_id AS BINARY)<=>CAST(NEW.budget_root_work_item_id AS BINARY)) OR NOT(CAST(OLD.delegation_tool_call_id AS BINARY)<=>CAST(NEW.delegation_tool_call_id AS BINARY)) OR NOT(CAST(OLD.budget_mode AS BINARY)<=>CAST(NEW.budget_mode AS BINARY)) OR NEW.generation<>OLD.generation+1 OR (OLD.settled AND (NOT NEW.settled OR NEW.reserved_tokens<OLD.reserved_tokens)) OR (NOT OLD.settled AND NOT NEW.settled AND NEW.reserved_tokens>OLD.reserved_tokens) OR (OLD.model_call_id IS NOT NULL AND NOT(CAST(OLD.model_call_id AS BINARY)<=>CAST(NEW.model_call_id AS BINARY))) OR NOT EXISTS ("+slotRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_SLOT_IMMUTABLE'; END IF; END");
            sql(c,"CREATE TRIGGER trg_model_slot_delete BEFORE DELETE ON ai_team_model_slot FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_SLOT_RETAINED'");
            for(String event:List.of("INSERT","UPDATE")) {
                sql(c,"CREATE TRIGGER trg_model_charge_"+event.toLowerCase(Locale.ROOT)+" BEFORE "+event+" ON ai_team_model_charge FOR EACH ROW BEGIN "+(event.equals("UPDATE")?chargeUpdateGuard():"")+"IF NOT EXISTS ("+chargeRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_CHARGE_RELATION'; END IF; END");
                sql(c,"CREATE TRIGGER trg_model_mirror_"+event.toLowerCase(Locale.ROOT)+" AFTER "+event+" ON ai_team_model_slot FOR EACH ROW "+(event.equals("INSERT")?"INSERT INTO ai_team_model_charge(slot_id,budget_root_work_item_id,reserved_tokens,generation) VALUES(NEW.id,NEW.budget_root_work_item_id,NEW.reserved_tokens,NEW.generation)":"UPDATE ai_team_model_charge SET reserved_tokens=NEW.reserved_tokens,generation=NEW.generation WHERE slot_id=NEW.id"));
            }
            sql(c,"CREATE TRIGGER trg_model_charge_delete BEFORE DELETE ON ai_team_model_charge FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_CHARGE_RETAINED'");
            sql(c,"CREATE TRIGGER trg_model_slot_delegation AFTER INSERT ON ai_team_delegation FOR EACH ROW BEGIN "+delegationInsert("NEW")+" END");
            sql(c,"CREATE TRIGGER trg_model_slot_work BEFORE INSERT ON ai_team_work_item FOR EACH ROW BEGIN IF NEW.routing_version=3 AND NOT EXISTS ("+childRelation("NEW")+") THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_CHILD_ENVELOPE'; END IF; END");
            sql(c,"CREATE TRIGGER trg_model_slot_work_update BEFORE UPDATE ON ai_team_work_item FOR EACH ROW BEGIN "+workBindingGuard()+" END");
            for(String event:List.of("INSERT","UPDATE")) sql(c,"CREATE TRIGGER trg_model_slot_call_"+event.toLowerCase(Locale.ROOT)+" AFTER "+event+" ON ai_team_call FOR EACH ROW BEGIN "+modelMutation("NEW",event.equals("INSERT"))+" END");
        }
    }
    private static String root(String w) {return "(CASE WHEN "+w+".routing_version=1 THEN (SELECT t.work_item_id FROM ai_team_routing_target t WHERE t.plan_id="+w+".routing_plan_id AND t.work_item_id IS NOT NULL AND t.ordinal=(SELECT MIN(t2.ordinal) FROM ai_team_routing_target t2 WHERE t2.plan_id="+w+".routing_plan_id AND t2.work_item_id IS NOT NULL)) ELSE "+w+".root_work_item_id END)";}
    private static String childRelation(String n) {return "SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item p ON p.id=d.parent_work_item_id JOIN ai_team_model_slot s ON s.delegation_tool_call_id=d.tool_call_id WHERE d.child_work_item_id="+n+".id AND s.work_item_id="+n+".id AND s.budget_root_work_item_id=d.budget_root_work_item_id AND s.budget_mode=p.budget_mode AND d.budget_root_work_item_id="+root("p")+" AND p.budget_mode="+n+".budget_mode AND "+n+".max_model_calls=1 AND "+n+".max_calls=1 AND ((p.budget_mode='STRICT' AND "+n+".max_tokens=d.reserved_tokens AND d.reserved_tokens>0) OR (p.budget_mode='ACTUAL_USAGE' AND d.reserved_tokens=0 AND "+n+".max_tokens>=0))";}
    private static String slotRelation(String n) {
        String delegated=n+".delegation_tool_call_id IS NOT NULL AND EXISTS (SELECT 1 FROM ai_team_delegation d JOIN ai_team_work_item p ON p.id=d.parent_work_item_id WHERE d.tool_call_id="+n+".delegation_tool_call_id AND d.child_work_item_id="+n+".work_item_id AND d.budget_root_work_item_id="+n+".budget_root_work_item_id AND d.budget_root_work_item_id="+root("p")+" AND p.budget_mode="+n+".budget_mode AND (("+n+".model_call_id IS NULL AND "+n+".settled=FALSE AND d.reserved_tokens="+n+".reserved_tokens) OR EXISTS (SELECT 1 FROM ai_team_call m WHERE m.id="+n+".model_call_id AND m.work_item_id=d.child_work_item_id AND m.call_kind='MODEL' AND ("+n+".budget_mode='ACTUAL_USAGE' OR m.reserved_tokens<=d.reserved_tokens) AND "+charge("m",n)+")))";
        String direct=n+".delegation_tool_call_id IS NULL AND EXISTS (SELECT 1 FROM ai_team_call m JOIN ai_team_work_item w ON w.id=m.work_item_id WHERE m.id="+n+".model_call_id AND m.call_kind='MODEL' AND w.routing_version IN (1,2) AND w.id="+n+".work_item_id AND "+root("w")+"="+n+".budget_root_work_item_id AND w.budget_mode="+n+".budget_mode AND "+charge("m",n)+")";
        return "SELECT 1 WHERE (("+delegated+") OR ("+direct+"))";
    }
    private static String chargeRelation(String n) {return "SELECT 1 FROM ai_team_model_slot s WHERE s.id="+n+".slot_id AND s.budget_root_work_item_id="+n+".budget_root_work_item_id AND s.reserved_tokens="+n+".reserved_tokens AND s.generation="+n+".generation";}
    // OLD is the current, locked UPDATE version, not the caller's RR read view.
    // Never lock slot here: this trigger is nested under a slot mutation. The
    // strictly advancing generation rejects every historical slot snapshot.
    private static String chargeUpdateGuard() {
        return "IF NOT(CAST(OLD.slot_id AS BINARY)<=>CAST(NEW.slot_id AS BINARY)) OR NOT(CAST(OLD.budget_root_work_item_id AS BINARY)<=>CAST(NEW.budget_root_work_item_id AS BINARY)) OR NEW.generation<>OLD.generation+1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_CHARGE_IMMUTABLE'; END IF; ";
    }
    private static final List<String> WORK_BINDING=List.of("id","root_work_item_id","routing_version","routing_plan_id","budget_mode","max_model_calls","max_calls","max_tokens");
    private static String workBindingGuard() {
        return "IF "+String.join(" OR ",WORK_BINDING.stream().map(k->"NOT(CAST(OLD."+k+" AS BINARY)<=>CAST(NEW."+k+" AS BINARY))").toList())+" THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_WORK_BINDING'; END IF;";
    }
    private static String charge(String m,String n) {return n+".settled=("+m+".settlement_state='SETTLED') AND "+n+".reserved_tokens=CASE WHEN "+n+".budget_mode='ACTUAL_USAGE' THEN 0 WHEN "+m+".settlement_state='SETTLED' THEN "+m+".settled_tokens ELSE "+m+".reserved_tokens END";}
    private static String delegationInsert(String n) {return "IF NOT EXISTS(SELECT 1 FROM ai_team_work_item p JOIN ai_team_tool_call t ON t.id="+n+".tool_call_id WHERE p.id="+n+".parent_work_item_id AND p.routing_version=2 AND "+root("p")+"="+n+".budget_root_work_item_id AND ((p.budget_mode='STRICT' AND "+n+".reserved_tokens>0) OR (p.budget_mode='ACTUAL_USAGE' AND "+n+".reserved_tokens=0))) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_DELEGATION_ROOT'; END IF; INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,reserved_tokens,budget_mode) SELECT CONCAT('delegation:',"+n+".tool_call_id),"+n+".budget_root_work_item_id,"+n+".child_work_item_id,"+n+".tool_call_id,"+n+".reserved_tokens,p.budget_mode FROM ai_team_work_item p WHERE p.id="+n+".parent_work_item_id;";}
    private static String modelMutation(String n,boolean insert) {
        String basic="IF "+n+".call_kind='MODEL' THEN ";
        if(insert) basic+="IF EXISTS(SELECT 1 FROM ai_team_work_item w WHERE w.id="+n+".work_item_id AND w.routing_version=3) THEN UPDATE ai_team_model_slot SET model_call_id="+n+".id,reserved_tokens=CASE WHEN budget_mode='ACTUAL_USAGE' THEN 0 WHEN "+n+".settlement_state='SETTLED' THEN "+n+".settled_tokens ELSE "+n+".reserved_tokens END,settled=("+n+".settlement_state='SETTLED'),generation=generation+1 WHERE work_item_id="+n+".work_item_id AND delegation_tool_call_id IS NOT NULL AND model_call_id IS NULL AND (budget_mode='ACTUAL_USAGE' OR reserved_tokens>="+n+".reserved_tokens); IF ROW_COUNT()<>1 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MODEL_SLOT_REQUIRED'; END IF; ELSEIF EXISTS(SELECT 1 FROM ai_team_work_item w WHERE w.id="+n+".work_item_id AND w.routing_version IN (1,2)) THEN INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,model_call_id,reserved_tokens,budget_mode,settled) SELECT CONCAT('model:',"+n+".id),"+root("w")+",w.id,"+n+".id,CASE WHEN w.budget_mode='ACTUAL_USAGE' THEN 0 WHEN "+n+".settlement_state='SETTLED' THEN "+n+".settled_tokens ELSE "+n+".reserved_tokens END,w.budget_mode,("+n+".settlement_state='SETTLED') FROM ai_team_work_item w WHERE w.id="+n+".work_item_id; END IF; ";
        else basic+="IF "+n+".settlement_state='SETTLED' THEN UPDATE ai_team_model_slot SET reserved_tokens=CASE WHEN budget_mode='ACTUAL_USAGE' THEN 0 ELSE "+n+".settled_tokens END,settled=TRUE,generation=generation+1 WHERE model_call_id="+n+".id; END IF; ";
        return basic+"END IF;";
    }
    public static void check(Connection c,String kind,Object[] old,Object[] next)throws SQLException {
        String table=switch(kind){case "slot","mirror"->"ai_team_model_slot";case "charge"->"ai_team_model_charge";case "delegation"->"ai_team_delegation";case "work"->"ai_team_work_item";default->"ai_team_call";};
        if(next==null)throw error("MODEL_SLOT_RETAINED");Map<String,Object> n=row(c,table,next);
        if(kind.equals("charge")){
            if(old!=null){var o=row(c,table,old);for(String key:List.of("slot_id","budget_root_work_item_id"))if(!Objects.equals(o.get(key),n.get(key)))throw error("MODEL_CHARGE_IMMUTABLE");if(((Number)n.get("generation")).longValue()!=Math.addExact(((Number)o.get("generation")).longValue(),1))throw error("MODEL_CHARGE_IMMUTABLE");}
            if(!exists(c,chargeRelation("n"),n))throw error("MODEL_CHARGE_RELATION");return;
        }
        if(kind.equals("mirror")) {
            if(old==null)update(c,"INSERT INTO ai_team_model_charge(slot_id,budget_root_work_item_id,reserved_tokens,generation) VALUES(?,?,?,?)",n.get("id"),n.get("budget_root_work_item_id"),n.get("reserved_tokens"),n.get("generation"));
            else update(c,"UPDATE ai_team_model_charge SET reserved_tokens=?,generation=? WHERE slot_id=?",n.get("reserved_tokens"),n.get("generation"),n.get("id"));
            return;
        }
        if(kind.equals("slot")) {
            if(old!=null){var o=row(c,table,old);for(String key:List.of("id","budget_root_work_item_id","work_item_id","delegation_tool_call_id","budget_mode"))if(!Objects.equals(o.get(key),n.get(key)))throw error("MODEL_SLOT_IMMUTABLE");long before=((Number)o.get("reserved_tokens")).longValue(),after=((Number)n.get("reserved_tokens")).longValue();boolean was=(Boolean)o.get("settled"),is=(Boolean)n.get("settled");if(((Number)n.get("generation")).longValue()!=Math.addExact(((Number)o.get("generation")).longValue(),1) || was&&(!is||after<before) || !was&&!is&&after>before || o.get("model_call_id")!=null && !Objects.equals(o.get("model_call_id"),n.get("model_call_id")))throw error("MODEL_SLOT_IMMUTABLE");}
            if(!slotRelationCheck(c,n))throw error("MODEL_SLOT_RELATION");
            if(old==null) {
                try(var p=c.prepareStatement("SELECT b.max_calls,b.max_tokens,w.budget_mode FROM ai_team_model_budget b JOIN ai_team_work_item w ON w.id=b.root_work_item_id WHERE b.root_work_item_id=? FOR UPDATE")) {
                    p.setObject(1,n.get("budget_root_work_item_id"));try(var r=p.executeQuery()){if(!r.next())throw error("MODEL_SLOT_REQUIRED");long calls=r.getLong(1),tokens=r.getLong(2);String mode=r.getString(3);
                        long usedCalls=0,usedTokens=0;
                        try(var q=c.prepareStatement("SELECT reserved_tokens FROM ai_team_model_charge WHERE budget_root_work_item_id=? FOR UPDATE")){q.setObject(1,n.get("budget_root_work_item_id"));try(var s=q.executeQuery()){while(s.next()){usedCalls++;usedTokens+=s.getLong(1);}}}
                        long admission=((Number)n.get("reserved_tokens")).longValue();
                        if(n.get("model_call_id")!=null)try(var q=c.prepareStatement("SELECT reserved_tokens FROM ai_team_call WHERE id=?")){q.setObject(1,n.get("model_call_id"));try(var s=q.executeQuery()){if(s.next())admission=Math.max(admission,s.getLong(1));}}
                        if(!mode.equals(n.get("budget_mode")) || usedCalls>=calls || mode.equals("STRICT") && admission>tokens-usedTokens)throw error("MODEL_SLOT_BUDGET");
                    }
                }
            }return;
        }
        if(kind.equals("work")){
            if(old!=null){var o=row(c,table,old);for(String key:WORK_BINDING)if(!Objects.equals(o.get(key),n.get(key)))throw error("MODEL_WORK_BINDING");}
            else if(Integer.valueOf(3).equals(n.get("routing_version"))&&!childRelationCheck(c,n))throw error("MODEL_CHILD_ENVELOPE");return;
        }
        if(kind.equals("delegation")) {
            String parent=(String)n.get("parent_work_item_id");
            try(var p=c.prepareStatement("SELECT "+root("w")+",budget_mode FROM ai_team_work_item w WHERE w.id=? AND routing_version=2")){p.setString(1,parent);try(var r=p.executeQuery()){if(!r.next()||!r.getString(1).equals(n.get("budget_root_work_item_id")))throw error("MODEL_DELEGATION_ROOT");String mode=r.getString(2);long tokens=((Number)n.get("reserved_tokens")).longValue();if(mode.equals("STRICT")?tokens<=0:tokens!=0)throw error("MODEL_DELEGATION_ENVELOPE");
                update(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,reserved_tokens,budget_mode) VALUES(?,?,?,?,?,?)","delegation:"+n.get("tool_call_id"),n.get("budget_root_work_item_id"),n.get("child_work_item_id"),n.get("tool_call_id"),tokens,mode);}}
            return;
        }
        if(!"MODEL".equals(n.get("call_kind")))return;
        if(old==null) {
            try(var p=c.prepareStatement("SELECT routing_version,"+root("w")+",budget_mode FROM ai_team_work_item w WHERE id=?")){p.setObject(1,n.get("work_item_id"));try(var r=p.executeQuery()){r.next();int v=r.getInt(1);String root=r.getString(2),mode=r.getString(3);long tokens=mode.equals("ACTUAL_USAGE")?0:((Number)n.get("reserved_tokens")).longValue();
                boolean settled="SETTLED".equals(n.get("settlement_state"));long charge=settled&&!mode.equals("ACTUAL_USAGE")?((Number)n.get("settled_tokens")).longValue():tokens;
                if(v==3){if(update(c,"UPDATE ai_team_model_slot SET model_call_id=?,reserved_tokens=?,settled=?,generation=generation+1 WHERE work_item_id=? AND delegation_tool_call_id IS NOT NULL AND model_call_id IS NULL AND (budget_mode='ACTUAL_USAGE' OR reserved_tokens>=?)",n.get("id"),charge,settled,n.get("work_item_id"),tokens)!=1)throw error("MODEL_SLOT_REQUIRED");}
                else if(v==1||v==2)update(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,model_call_id,reserved_tokens,budget_mode,settled) VALUES(?,?,?,?,?,?,?)","model:"+n.get("id"),root,n.get("work_item_id"),n.get("id"),charge,mode,settled);
            }}
        }
        if(old!=null && "SETTLED".equals(n.get("settlement_state")))update(c,"UPDATE ai_team_model_slot SET reserved_tokens=CASE WHEN budget_mode='ACTUAL_USAGE' THEN 0 ELSE ? END,settled=TRUE,generation=generation+1 WHERE model_call_id=?",n.get("settled_tokens"),n.get("id"));
    }
    private static boolean exists(Connection c,String relation,Map<String,Object> n)throws SQLException {
        var keys=new ArrayList<>(n.keySet());String derived="(SELECT "+String.join(",",keys.stream().map(k->"CAST(? AS "+(n.get(k) instanceof Boolean?"BOOLEAN":n.get(k) instanceof Number?"BIGINT":n.get(k) instanceof java.time.LocalDateTime||n.get(k) instanceof Timestamp?"TIMESTAMP":"VARCHAR")+") "+k).toList())+") n";
        try(var p=c.prepareStatement("SELECT count(*) FROM "+derived+" WHERE EXISTS("+relation+")")){for(int i=0;i<keys.size();i++)p.setObject(i+1,n.get(keys.get(i)));try(var r=p.executeQuery()){r.next();return r.getInt(1)==1;}}
    }
    private static boolean slotRelationCheck(Connection c,Map<String,Object> n)throws SQLException {
        return exists(c,slotRelation("n"),n);
    }
    private static boolean childRelationCheck(Connection c,Map<String,Object> n)throws SQLException {
        return exists(c,childRelation("n"),n);
    }
    private static Map<String,Object> row(Connection c,String table,Object[] values)throws SQLException {var map=new LinkedHashMap<String,Object>();try(var s=c.createStatement();var r=s.executeQuery("SELECT * FROM "+table+" WHERE 1=0")){var m=r.getMetaData();for(int i=1;i<=m.getColumnCount();i++)map.put(m.getColumnName(i).toLowerCase(Locale.ROOT),values[i-1]);}return map;}
    private static int update(Connection c,String text,Object...args)throws SQLException{try(var p=c.prepareStatement(text)){for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);return p.executeUpdate();}}
    private static void trigger(Connection c,String kind,String table,String events)throws SQLException{String source="org.h2.api.Trigger create(){return new org.h2.api.Trigger(){public void fire(java.sql.Connection c,Object[] o,Object[] n)throws java.sql.SQLException{"+V1_2_17_1__agent_team_model_budget_guards.class.getName()+".check(c,\""+kind+"\",o,n);}};}";sql(c,"CREATE TRIGGER trg_model_slot_"+kind+" "+events+" ON "+table+" FOR EACH ROW AS '"+source.replace("'","''")+"'");}
    private static SQLException error(String reason){return new SQLException(reason,"45000");}
    private static void sql(Connection c,String text)throws SQLException{try(var s=c.createStatement()){s.execute(text);}}
}
