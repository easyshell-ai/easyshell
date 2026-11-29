package com.easyshell.server.ai.resource;

import db.migration.V1_2_17_1__agent_team_model_budget_guards;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Bare SQL tests of V17.1 itself. The deliberately minimal predecessor schema
 * isolates these guards; full Flyway/MySQL resource tests cover earlier migrations. */
public class AgentTeamModelBudgetGuardsTest {
    @Test void h2BareSqlCannotForgeRootChargeEnvelopeOrBinding() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:slot_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "")) {
            prove(c);
        }
    }

    @Test void h2ReportedOverageIsChargedAndBlocksLaterAdmission() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:overage_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "")) {
            prove(c);
            proveReportedOverage(c);
        }
    }

    static void proveReportedOverage(Connection c) throws SQLException {
        // The direct call is still reserved at 10; delegated settled charge is 10,
        // and the other delegated envelope is 20. Actual usage may exceed 10.
        sql(c,"UPDATE ai_team_model_budget SET max_calls=4 WHERE root_work_item_id='root'");
        sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=80 WHERE id='direct'");
        assertEquals(80,scalar(c,"SELECT settled_tokens FROM ai_team_call WHERE id='direct'"));
        assertEquals(80,scalar(c,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='direct'"));
        assertEquals(80,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:direct'"));
        assertEquals(3,scalar(c,"SELECT COUNT(*) FROM ai_team_model_charge WHERE budget_root_work_item_id='root'"));
        reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=81 WHERE slot_id='model:direct'");
        reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,settled=FALSE,reserved_tokens=10 WHERE model_call_id='direct'");
        sql(c,"UPDATE ai_team_call SET settled_tokens=81 WHERE id='direct'");
        assertEquals(81,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:direct'"));
        reject(c,"INSERT INTO ai_team_call VALUES('after-overage','root','MODEL','RESERVED',1,0)");
    }

    @Test void h2SettledInsertUsesOneMutation() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:settled_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "")) {
            proveSettledInsert(c);
        }
    }

    static void proveSettledInsert(Connection c) throws Exception {
        schema(c);
        Context context=(Context)Proxy.newProxyInstance(Context.class.getClassLoader(),new Class<?>[]{Context.class},
                (proxy,method,args)->method.getName().equals("getConnection")?c:null);
        new V1_2_17_1__agent_team_model_budget_guards().migrate(context);
        reject(c,"INSERT INTO ai_team_call VALUES('forged-cheap-settlement','root','MODEL','SETTLED',101,1)");
        reject(c,"INSERT INTO ai_team_call VALUES('new-overage-settlement','root','MODEL','SETTLED',10,101)");
        sql(c,"INSERT INTO ai_team_call VALUES('settled-direct','root','MODEL','SETTLED',10,12)");
        assertEquals(12,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:settled-direct'"));
        sql(c,"INSERT INTO ai_team_delegation VALUES('tool','root','root','settled-child',40)");
        sql(c,"INSERT INTO ai_team_work_item VALUES('settled-child',3,NULL,'settled-child','STRICT',1,1,40)");
        sql(c,"INSERT INTO ai_team_call VALUES('settled-child-call','settled-child','MODEL','SETTLED',30,50)");
        assertEquals(50,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='delegation:tool'"));
        assertEquals(1,scalar(c,"SELECT generation FROM ai_team_model_charge WHERE slot_id='delegation:tool'"));
    }

    @Test void h2HistoricalOverageMigratesAsDebt() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:history_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "")) {
            proveHistoricalOverage(c);
        }
    }

    static void proveHistoricalOverage(Connection c) throws Exception {
        schema(c);
        sql(c,"INSERT INTO ai_team_call VALUES('historic','root','MODEL','SETTLED',10,150)");
        sql(c,"INSERT INTO ai_team_call VALUES('revision-a','other','MODEL','SETTLED',80,70)");
        sql(c,"INSERT INTO ai_team_call VALUES('revision-b','other','MODEL','RESERVED',80,0)");
        Context context=(Context)Proxy.newProxyInstance(Context.class.getClassLoader(),new Class<?>[]{Context.class},
                (proxy,method,args)->method.getName().equals("getConnection")?c:null);
        new V1_2_17_1__agent_team_model_budget_guards().migrate(context);
        assertEquals(150,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:historic'"));
        assertEquals(150,scalar(c,"SELECT SUM(reserved_tokens) FROM ai_team_model_charge WHERE budget_root_work_item_id='other'"));
        reject(c,"INSERT INTO ai_team_call VALUES('after-revision','other','MODEL','RESERVED',1,0)");
        reject(c,"INSERT INTO ai_team_call VALUES('after-history','root','MODEL','RESERVED',1,0)");
    }

    static void prove(Connection c) throws Exception {
        schema(c);
        Context context=(Context)Proxy.newProxyInstance(Context.class.getClassLoader(),new Class<?>[]{Context.class},
                (proxy,method,args)->method.getName().equals("getConnection")?c:null);
        new V1_2_17_1__agent_team_model_budget_guards().migrate(context);
        boolean rootIndexed=false;
        for(String table:new String[]{"ai_team_model_slot","ai_team_model_charge"}) {
            int count=0;
            try(var columns=c.getMetaData().getColumns(null,null,table,null)) {
                while(columns.next()) {
                    count++;
                    String name=columns.getString("COLUMN_NAME");
                    if(java.util.Set.of("generation","reserved_tokens","settled").contains(name))
                        assertEquals(DatabaseMetaData.columnNoNulls,columns.getInt("NULLABLE"),name);
                    if(table.equals("ai_team_model_slot") && java.util.Set.of("generation","settled").contains(name))
                        assertNotNull(columns.getString("COLUMN_DEF"),name);
                }
            }
            assertEquals(table.equals("ai_team_model_slot")?9:4,count);
        }
        try(var indexes=c.getMetaData().getIndexInfo(null,null,"ai_team_model_charge",false,false)) {
            while(indexes.next())if("ix_model_charge_root".equalsIgnoreCase(indexes.getString("INDEX_NAME"))
                    && "budget_root_work_item_id".equalsIgnoreCase(indexes.getString("COLUMN_NAME")))rootIndexed=true;
        }
        assertTrue(rootIndexed,"Budget current reads need a root index, not a cross-root full scan");
        sql(c,"INSERT INTO ai_team_delegation VALUES('tool','root','root','child',40)");
        reject(c,"UPDATE ai_team_model_slot SET settled=TRUE,generation=generation+1 WHERE delegation_tool_call_id='tool'");
        assertEquals(0,scalar(c,"SELECT generation FROM ai_team_model_slot WHERE delegation_tool_call_id='tool'"));
        sql(c,"INSERT INTO ai_team_work_item VALUES('child',3,NULL,'child','STRICT',1,1,40)");
        reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,reserved_tokens=0 WHERE delegation_tool_call_id='tool'");
        reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,budget_root_work_item_id='other' WHERE delegation_tool_call_id='tool'");
        reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=0 WHERE slot_id='delegation:tool'");
        reject(c,"DELETE FROM ai_team_model_charge");
        reject(c,"DELETE FROM ai_team_model_slot");
        reject(c,"UPDATE ai_team_work_item SET root_work_item_id='other' WHERE id='root'");
        reject(c,"UPDATE ai_team_work_item SET max_tokens=41 WHERE id='child'");
        sql(c,"INSERT INTO ai_team_delegation VALUES('bad','root','root','bad-child',20)");
        reject(c,"INSERT INTO ai_team_work_item VALUES('bad-child',3,NULL,'bad-child','STRICT',1,1,21)");
        reject(c,"INSERT INTO ai_team_delegation VALUES('too-large','root','root','too-large-child',41)");
        reject(c,"INSERT INTO ai_team_delegation VALUES('wrong-parent-root','root','other','wrong-root-child',1)");
        sql(c,"INSERT INTO ai_team_call VALUES('model','child','MODEL','RESERVED',30,0)");
        sql(c,"INSERT INTO ai_team_call VALUES('direct','root','MODEL','RESERVED',10,0)");
        assertTrue(assertThrows(SQLException.class,()->sql(c,"UPDATE ai_team_model_slot SET generation=generation+1,reserved_tokens=29 WHERE model_call_id='model'")).getMessage().contains(c.getMetaData().getDatabaseProductName().equals("H2")?"MODEL_SLOT_RELATION":"MODEL_SLOT_IMMUTABLE"));
        reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,model_call_id=NULL WHERE model_call_id='model'");
        reject(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,model_call_id,reserved_tokens,budget_mode) VALUES('forged','other','child',NULL,'model',30,'STRICT')");
        reject(c,"UPDATE ai_team_model_slot SET generation=generation+1,reserved_tokens=9 WHERE model_call_id='direct'");
        reject(c,"INSERT INTO ai_team_model_slot(id,budget_root_work_item_id,work_item_id,delegation_tool_call_id,model_call_id,reserved_tokens,budget_mode) VALUES('wrong-root','other','root',NULL,'not-a-call',10,'STRICT')");
        // STRICT settlement releases tokens, never a call. Its charge must be exact.
        sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=10 WHERE id='model'");
        assertEquals(10,scalar(c,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='model'"));
        assertEquals(10,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='delegation:tool'"));
        reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=30 WHERE slot_id='delegation:tool'");
        reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,slot_id='renamed' WHERE slot_id='delegation:tool'");
        reject(c,"UPDATE ai_team_model_charge SET generation=generation+1,budget_root_work_item_id='other' WHERE slot_id='delegation:tool'");
        assertTrue(assertThrows(SQLException.class,()->sql(c,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=9 WHERE slot_id='delegation:tool'")).getMessage().contains("MODEL_CHARGE_RELATION"));
        // No token ceiling in ACTUAL_USAGE, including max_tokens=0 child envelopes.
        sql(c,"INSERT INTO ai_team_delegation VALUES('actual-tool','actual','actual','actual-child',0)");
        sql(c,"INSERT INTO ai_team_work_item VALUES('actual-child',3,NULL,'actual-child','ACTUAL_USAGE',1,1,0)");
        sql(c,"INSERT INTO ai_team_call VALUES('actual-model','actual-child','MODEL','RESERVED',0,0)");
        sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=999999 WHERE id='actual-model'");
        assertEquals(0,scalar(c,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='actual-model'"));
        reject(c,"INSERT INTO ai_team_delegation VALUES('overflow','actual','actual','overflow-child',0)");
    }

    static void schema(Connection c) throws SQLException {
        sql(c,"CREATE TABLE ai_team_work_item(id varchar(64) PRIMARY KEY,routing_version int,routing_plan_id varchar(64),root_work_item_id varchar(64),budget_mode varchar(16),max_model_calls bigint,max_calls bigint,max_tokens bigint)");
        sql(c,"CREATE TABLE ai_team_model_budget(root_work_item_id varchar(64) PRIMARY KEY,max_calls bigint,max_tokens bigint)");
        sql(c,"CREATE TABLE ai_team_delegation(tool_call_id varchar(64) PRIMARY KEY,parent_work_item_id varchar(64),budget_root_work_item_id varchar(64),child_work_item_id varchar(64),reserved_tokens bigint)");
        sql(c,"CREATE TABLE ai_team_call(id varchar(64) PRIMARY KEY,work_item_id varchar(64),call_kind varchar(16),settlement_state varchar(16),reserved_tokens bigint,settled_tokens bigint)");
        sql(c,"CREATE TABLE ai_team_tool_call(id varchar(64) PRIMARY KEY)");
        sql(c,"CREATE TABLE ai_team_routing_target(plan_id varchar(64),work_item_id varchar(64),ordinal int)");
        for(String root:new String[]{"root","other","actual"}) {
            String mode=root.equals("actual")?"ACTUAL_USAGE":"STRICT";
            sql(c,"INSERT INTO ai_team_work_item VALUES('"+root+"',2,NULL,'"+root+"','"+mode+"',2,2,100)");
            sql(c,"INSERT INTO ai_team_model_budget VALUES('"+root+"',"+(root.equals("actual")?1:3)+",100)");
        }
        for(String tool:new String[]{"tool","bad","actual-tool","overflow","too-large","wrong-parent-root"})sql(c,"INSERT INTO ai_team_tool_call VALUES('"+tool+"')");
    }
    static void sql(Connection c,String text)throws SQLException {try(var s=c.createStatement()){s.execute(text);}}
    static void reject(Connection c,String text){assertThrows(SQLException.class,()->sql(c,text),text);}
    static long scalar(Connection c,String text)throws SQLException {try(var s=c.createStatement();var r=s.executeQuery(text)){assertTrue(r.next());return r.getLong(1);}}

    static void proveOldSnapshotCannotOversubscribe(Connection first,Connection second)throws Exception {
        sql(first,"INSERT INTO ai_team_work_item VALUES('rr',2,NULL,'rr','ACTUAL_USAGE',1,1,0)");
        sql(first,"INSERT INTO ai_team_model_budget VALUES('rr',1,1)");
        sql(first,"INSERT INTO ai_team_tool_call VALUES('rr-first')");
        sql(first,"INSERT INTO ai_team_tool_call VALUES('rr-second')");
        first.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        second.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        first.setAutoCommit(false);second.setAutoCommit(false);
        try {
            scalar(first,"SELECT COUNT(*) FROM ai_team_model_charge");
            long snapshot=scalar(second,"SELECT COUNT(*) FROM ai_team_model_charge");
            sql(first,"INSERT INTO ai_team_delegation VALUES('rr-first','rr','rr','rr-child',0)");
            first.commit();
            assertEquals(snapshot,scalar(second,"SELECT COUNT(*) FROM ai_team_model_charge"),"Second transaction must really retain a stale RR snapshot");
            reject(second,"INSERT INTO ai_team_delegation VALUES('rr-second','rr','rr','rr-child-second',0)");
            second.rollback();
            assertEquals(1,scalar(first,"SELECT COUNT(*) FROM ai_team_model_slot WHERE budget_root_work_item_id='rr'"));
        } finally {first.rollback();second.rollback();first.setAutoCommit(true);second.setAutoCommit(true);}
    }

    static void proveStaleChargeCannotRestoreHistoricalReservation(Connection writer,Connection stale)throws Exception {
        writer.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        writer.setAutoCommit(false);stale.setAutoCommit(false);
        try {
            // prove() leaves this direct MODEL reserved at 10. Establish a real
            // old snapshot before another transaction settles it down to 3.
            assertEquals(10,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='direct'"));
            assertEquals(10,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:direct'"));
            sql(writer,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=3 WHERE id='direct'");
            writer.commit();
            assertEquals(10,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='direct'"),"Retain the historical slot read view");
            // UPDATE OLD is current (3), even though chargeRelation's ordinary
            // slot read can still see 10. The monotonic CAS must reject this.
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=10 WHERE slot_id='model:direct'");
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=2 WHERE slot_id='model:direct'");
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=10 WHERE slot_id='model:direct'");
            stale.rollback();
            assertEquals(3,scalar(writer,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:direct'"));
            assertEquals(3,scalar(writer,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='direct'"));
        } finally {writer.rollback();stale.rollback();writer.setAutoCommit(true);stale.setAutoCommit(true);}
    }

    static void proveStaleSlotCannotUndoOverage(Connection writer,Connection stale)throws Exception {
        sql(writer,"INSERT INTO ai_team_work_item VALUES('overage-rr',2,NULL,'overage-rr','STRICT',3,3,100)");
        sql(writer,"INSERT INTO ai_team_model_budget VALUES('overage-rr',3,100)");
        sql(writer,"INSERT INTO ai_team_call VALUES('overage-call','overage-rr','MODEL','RESERVED',10,0)");
        writer.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        writer.setAutoCommit(false);stale.setAutoCommit(false);
        try {
            assertEquals(10,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='overage-call'"));
            assertEquals(0,scalar(stale,"SELECT settled_tokens FROM ai_team_call WHERE id='overage-call'"));
            sql(writer,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=80 WHERE id='overage-call'");
            writer.commit();
            assertEquals(0,scalar(stale,"SELECT settled_tokens FROM ai_team_call WHERE id='overage-call'"));
            reject(stale,"UPDATE ai_team_model_slot SET generation=generation+1,reserved_tokens=10 WHERE model_call_id='overage-call'");
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=10 WHERE slot_id='model:overage-call'");
            reject(stale,"UPDATE ai_team_model_slot SET generation=generation+1,settled=FALSE,reserved_tokens=10 WHERE model_call_id='overage-call'");
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=10 WHERE slot_id='model:overage-call'");
            stale.rollback();
            assertEquals(80,scalar(writer,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:overage-call'"));
        } finally {writer.rollback();stale.rollback();writer.setAutoCommit(true);stale.setAutoCommit(true);}
    }

    static void proveConcurrentOverageBlocksAdmission(Connection writer,Connection contender)throws Exception {
        sql(writer,"INSERT INTO ai_team_work_item VALUES('race',2,NULL,'race','STRICT',3,3,100)");
        sql(writer,"INSERT INTO ai_team_model_budget VALUES('race',3,100)");
        sql(writer,"INSERT INTO ai_team_call VALUES('race-call','race','MODEL','RESERVED',10,0)");
        writer.setAutoCommit(false);contender.setAutoCommit(false);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            scalar(contender,"SELECT COUNT(*) FROM ai_team_model_charge");
            sql(writer,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=101 WHERE id='race-call'");
            var started=new java.util.concurrent.CountDownLatch(1);
            var future=executor.submit(()->{started.countDown();try {sql(contender,"INSERT INTO ai_team_call VALUES('race-new','race','MODEL','RESERVED',1,0)");return "unexpected success";}catch(SQLException expected){return expected.getMessage();}});
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
            try {future.get(250,java.util.concurrent.TimeUnit.MILLISECONDS);fail("admission must wait for uncommitted charge");}
            catch(java.util.concurrent.TimeoutException expected) { }
            writer.commit();
            assertTrue(future.get(10,java.util.concurrent.TimeUnit.SECONDS).contains("MODEL_SLOT_BUDGET"),"committed overage must reject admission due to budget");
            contender.rollback();
            assertEquals(101,scalar(writer,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:race-call'"));
        } finally {writer.rollback();contender.rollback();writer.setAutoCommit(true);contender.setAutoCommit(true);executor.shutdownNow();}
    }

    static void proveAdmissionBeforeOverage(Connection admit,Connection settlement)throws Exception {
        sql(admit,"INSERT INTO ai_team_work_item VALUES('reverse',2,NULL,'reverse','STRICT',3,3,100)");
        sql(admit,"INSERT INTO ai_team_model_budget VALUES('reverse',3,100)");
        sql(admit,"INSERT INTO ai_team_call VALUES('reverse-existing','reverse','MODEL','RESERVED',10,0)");
        admit.setAutoCommit(false);settlement.setAutoCommit(false);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            sql(admit,"INSERT INTO ai_team_call VALUES('reverse-admitted','reverse','MODEL','RESERVED',20,0)");
            var started=new java.util.concurrent.CountDownLatch(1);
            var future=executor.submit(()->{started.countDown();sql(settlement,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=101 WHERE id='reverse-existing'");settlement.commit();return true;});
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
            admit.commit();
            assertTrue(future.get(10,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(20,scalar(admit,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:reverse-admitted'"));
            assertEquals(101,scalar(admit,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:reverse-existing'"));
            reject(admit,"INSERT INTO ai_team_call VALUES('reverse-after','reverse','MODEL','RESERVED',1,0)");
            admit.rollback();
        } finally {admit.rollback();settlement.rollback();admit.setAutoCommit(true);settlement.setAutoCommit(true);executor.shutdownNow();}
    }

    static void proveUnknownRetainsReservation(Connection c)throws Exception {
        sql(c,"INSERT INTO ai_team_work_item VALUES('unknown-root',2,NULL,'unknown-root','STRICT',3,3,100)");
        sql(c,"INSERT INTO ai_team_model_budget VALUES('unknown-root',3,100)");
        sql(c,"INSERT INTO ai_team_call VALUES('unknown-call','unknown-root','MODEL','RESERVED',90,0)");
        sql(c,"UPDATE ai_team_call SET settled_tokens=0 WHERE id='unknown-call'");
        assertEquals(90,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:unknown-call'"));
        reject(c,"INSERT INTO ai_team_call VALUES('unknown-next','unknown-root','MODEL','RESERVED',11,0)");
        sql(c,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=110 WHERE id='unknown-call'");
        assertEquals(110,scalar(c,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:unknown-call'"));
    }

    static void proveSettledRevisionAndDelegatedSnapshots(Connection writer,Connection stale)throws Exception {
        // Existing direct call has settled to 3. Its old settled image cannot
        // authorize a rollback after a legitimate revision to 80.
        stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        stale.setAutoCommit(false);
        try {
            assertEquals(3,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE model_call_id='direct'"));
            sql(writer,"UPDATE ai_team_call SET settled_tokens=80 WHERE id='direct'");
            reject(stale,"UPDATE ai_team_model_slot SET generation=generation+1,reserved_tokens=3 WHERE model_call_id='direct'");
            reject(stale,"UPDATE ai_team_model_charge SET generation=generation+1,reserved_tokens=3 WHERE slot_id='model:direct'");
            stale.rollback();
        } finally {stale.rollback();stale.setAutoCommit(true);}
        sql(writer,"INSERT INTO ai_team_work_item VALUES('snap-root',2,NULL,'snap-root','STRICT',3,3,100)");
        sql(writer,"INSERT INTO ai_team_model_budget VALUES('snap-root',3,100)");
        sql(writer,"INSERT INTO ai_team_tool_call VALUES('snap-tool')");
        sql(writer,"INSERT INTO ai_team_delegation VALUES('snap-tool','snap-root','snap-root','snap-child',40)");
        sql(writer,"INSERT INTO ai_team_work_item VALUES('snap-child',3,NULL,'snap-child','STRICT',1,1,40)");
        stale.setAutoCommit(false);
        try {
            assertEquals(40,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE id='delegation:snap-tool'"));
            sql(writer,"INSERT INTO ai_team_call VALUES('snap-call','snap-child','MODEL','RESERVED',30,0)");
            reject(stale,"UPDATE ai_team_model_slot SET model_call_id=NULL,reserved_tokens=40,generation=generation+1 WHERE id='delegation:snap-tool'");
            reject(stale,"UPDATE ai_team_model_charge SET reserved_tokens=40,generation=generation+1 WHERE slot_id='delegation:snap-tool'");
            stale.rollback();
            assertEquals(30,scalar(stale,"SELECT reserved_tokens FROM ai_team_model_slot WHERE id='delegation:snap-tool'"));
            sql(writer,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens=60 WHERE id='snap-call'");
            reject(stale,"UPDATE ai_team_model_slot SET settled=FALSE,reserved_tokens=30,generation=generation+1 WHERE id='delegation:snap-tool'");
            reject(stale,"UPDATE ai_team_model_charge SET reserved_tokens=30,generation=generation+1 WHERE slot_id='delegation:snap-tool'");
            stale.rollback();
            assertEquals(60,scalar(writer,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='delegation:snap-tool'"));
        } finally {stale.rollback();stale.setAutoCommit(true);}
    }

    static void proveDeadlockRollbackAndAccountingRetry(Connection admission,Connection settlement)throws Exception {
        sql(admission,"INSERT INTO ai_team_work_item VALUES('deadlock-root',2,NULL,'deadlock-root','STRICT',4,4,100)");
        sql(admission,"INSERT INTO ai_team_model_budget VALUES('deadlock-root',4,100)");
        sql(admission,"INSERT INTO ai_team_call VALUES('deadlock-call','deadlock-root','MODEL','RESERVED',10,0)");
        sql(admission,"SET SESSION innodb_lock_wait_timeout=5");
        sql(settlement,"SET SESSION innodb_lock_wait_timeout=5");
        sql(admission,"CREATE TABLE deadlock_weight(id int PRIMARY KEY,value_int int)");
        for(int i=0;i<32;i++)sql(admission,"INSERT INTO deadlock_weight VALUES("+i+",0)");
        admission.setAutoCommit(false);settlement.setAutoCommit(false);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        // A result already received from the provider survives transaction retry.
        final long receivedUsage=80;
        try {
            scalar(admission,"SELECT max_tokens FROM ai_team_model_budget WHERE root_work_item_id='deadlock-root' FOR UPDATE");
            sql(admission,"UPDATE deadlock_weight SET value_int=1");
            sql(settlement,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens="+receivedUsage+" WHERE id='deadlock-call'");
            var started=new java.util.concurrent.CountDownLatch(1);
            var future=executor.submit(()->{
                started.countDown();
                try {sql(settlement,"INSERT INTO ai_team_call VALUES('deadlock-second','deadlock-root','MODEL','RESERVED',5,0)");settlement.commit();return 0;}
                catch(SQLException failure){settlement.rollback();return failure.getErrorCode();}
            });
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
            try {future.get(250,java.util.concurrent.TimeUnit.MILLISECONDS);fail("settlement transaction should wait on root");}
            catch(java.util.concurrent.TimeoutException expected) { }
            int admissionError=0;
            try {sql(admission,"INSERT INTO ai_team_call VALUES('deadlock-first','deadlock-root','MODEL','RESERVED',5,0)");admission.commit();}
            catch(SQLException failure){admissionError=failure.getErrorCode();admission.rollback();}
            int settlementError=future.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(admissionError==1213 || settlementError==1213,"must observe real MySQL deadlock, not a timeout");
            assertTrue(admissionError==0 || admissionError==1213);
            assertTrue(settlementError==0 || settlementError==1213);
            assertEquals(1213,settlementError,"exercise accounting retry with settlement as the deadlock victim");
            if(settlementError==1213) {
                assertEquals(0,scalar(settlement,"SELECT settled_tokens FROM ai_team_call WHERE id='deadlock-call'"));
                assertEquals(10,scalar(settlement,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:deadlock-call'"));
                settlement.rollback();
                sql(settlement,"UPDATE ai_team_call SET settlement_state='SETTLED',settled_tokens="+receivedUsage+" WHERE id='deadlock-call'");
                settlement.commit();
            }
            assertEquals(receivedUsage,scalar(admission,"SELECT settled_tokens FROM ai_team_call WHERE id='deadlock-call'"));
            assertEquals(receivedUsage,scalar(admission,"SELECT reserved_tokens FROM ai_team_model_charge WHERE slot_id='model:deadlock-call'"));
        } finally {admission.rollback();settlement.rollback();admission.setAutoCommit(true);settlement.setAutoCommit(true);executor.shutdownNow();}
    }

    /** Allows a javac/java proof without starting another Gradle process. */
    public static void main(String[] args)throws Exception {new AgentTeamModelBudgetGuardsTest().h2ReportedOverageIsChargedAndBlocksLaterAdmission();}
}
