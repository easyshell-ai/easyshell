package com.easyshell.server.ai.resource;

import db.migration.V1_2_17__agent_team_delegation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.*;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Isolates V17's exact guard installer. ResourceSchemaWiringTest covers full history/JPA wiring. */
class AgentTeamSingleModelMigrationTest {
    @Test void h2HistoricalInputsAndNewProtocols() throws Exception {
        try(var c=DriverManager.getConnection("jdbc:h2:mem:single_"+UUID.randomUUID()+";MODE=MySQL", "sa", "")) {
            prove(c);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named="EASYSHELL_RESOURCE_MYSQL_URL",matches="(?s).+")
    void mysqlHistoricalInputsAndNewProtocols() throws Exception {
        var source=new GuardedResourceMySqlDataSource();
        try(var c=source.getConnection()) {
            source.requireGuardOnly(c);
            prove(c);
        }
    }

    private static void prove(Connection c) throws Exception {
        boolean h2=c.getMetaData().getDatabaseProductName().equals("H2");
        sql(c,"CREATE TABLE ai_team_work_item(id varchar(64) PRIMARY KEY,routing_version integer NOT NULL)");
        sql(c,"CREATE TABLE ai_team_call(id varchar(64) PRIMARY KEY,work_item_id varchar(64),call_kind varchar(16),model_phase varchar(16),model_input_id varchar(64),status varchar(16))");
        for(int v=0;v<=3;v++)sql(c,"INSERT INTO ai_team_work_item VALUES('work-"+v+"',"+v+")");
        // B1 had no input; B2 already had one. Neither may acquire the V17 unique key.
        insert(c,"old-a-0","work-0",null,null);
        insert(c,"old-b-0","work-0","historical-input-0",null);
        insert(c,"old-b-1","work-1","historical-input-1",null);
        insert(c,"old-b-2","work-2","historical-input-2",null);
        var install=V1_2_17__agent_team_delegation.class.getDeclaredMethod("installSingleModelGuard",Connection.class,boolean.class);
        install.setAccessible(true);
        install.invoke(null,c,h2);
        assertEquals(2,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE single_model_guard=0 AND single_model_work_id IS NULL"));
        assertEquals(2,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE single_model_guard=1 AND single_model_work_id=work_item_id"));
        assertEquals(3,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE model_input_id IS NOT NULL"));
        for(int v=1;v<=2;v++) {
            final int version=v;
            var duplicate=assertThrows(SQLException.class,()->insert(c,"second-existing-"+version,"work-"+version,"other-input",0));
            assertTrue(duplicate.getSQLState().startsWith("23"));
            reject(c,"UPDATE ai_team_call SET single_model_guard=0 WHERE id='old-b-"+v+"'");
        }
        for(int v=1;v<=3;v++) {
            sql(c,"INSERT INTO ai_team_work_item VALUES('fresh-"+v+"',"+v+")");
            // Explicit zero must be overridden; uniqueness must follow the trigger's value.
            insert(c,"new-"+v,"fresh-"+v,"new-input-"+v,0);
            assertEquals(1,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE id='new-"+v+"' AND single_model_guard=1 AND single_model_work_id='fresh-"+v+"'"));
            final int version=v;
            var duplicate=assertThrows(SQLException.class,()->insert(c,"duplicate-"+version,"fresh-"+version,"other-input",0));
            assertTrue(duplicate.getSQLState().startsWith("23"),"Duplicate must reach the unique constraint");
            reject(c,"UPDATE ai_team_call SET single_model_guard=0 WHERE id='new-"+v+"'");
            reject(c,"UPDATE ai_team_call SET model_phase='PLANNING' WHERE id='new-"+v+"'");
            reject(c,"UPDATE ai_team_call SET call_kind='TOOL' WHERE id='new-"+v+"'");
            reject(c,"UPDATE ai_team_call SET work_item_id='work-0' WHERE id='new-"+v+"'");
            sql(c,"UPDATE ai_team_call SET status='SUCCEEDED' WHERE id='new-"+v+"'");
        }
        reject(c,"UPDATE ai_team_call SET single_model_guard=1 WHERE id='old-b-0'");
        reject(c,"UPDATE ai_team_call SET work_item_id='work-3' WHERE id='old-b-0'");
        insert(c,"legacy-new-a","work-0","legacy-input",1);
        insert(c,"legacy-new-b","work-0",null,1);
        assertEquals(4,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE work_item_id='work-0' AND single_model_guard=0 AND single_model_work_id IS NULL"));
        // Omitted guard default is also DB-owned.
        sql(c,"INSERT INTO ai_team_work_item VALUES('omitted',2)");
        insert(c,"omitted","omitted","input",null);
        assertEquals(1,scalar(c,"SELECT single_model_guard FROM ai_team_call WHERE id='omitted'"));
        assertThrows(SQLException.class,()->insert(c,"omitted-duplicate","omitted","input",null));
        reject(c,"INSERT INTO ai_team_call(id,work_item_id,call_kind,model_phase,single_model_work_id) VALUES('forged-key','work-0','MODEL','SINGLE','fake')");
        assertEquals(1,scalar(c,"SELECT COUNT(*) FROM ai_team_call WHERE id LIKE 'old-b-%' AND model_input_id IS NOT NULL AND single_model_work_id IS NULL"));
    }

    private static void insert(Connection c,String id,String work,String input,Integer guard) throws SQLException {
        String columns="id,work_item_id,call_kind,model_phase,model_input_id,status";
        try(var p=c.prepareStatement("INSERT INTO ai_team_call("+columns+(guard==null?"":",single_model_guard")+") VALUES(?,?,'MODEL','SINGLE',?,'QUEUED'"+(guard==null?"":",?")+")")) {
            p.setString(1,id);p.setString(2,work);p.setString(3,input);if(guard!=null)p.setInt(4,guard);p.executeUpdate();
        }
    }
    private static void sql(Connection c,String text)throws SQLException {try(var s=c.createStatement()){s.execute(text);}}
    private static long scalar(Connection c,String text)throws SQLException {try(var s=c.createStatement();var r=s.executeQuery(text)){assertTrue(r.next());return r.getLong(1);}}
    private static void reject(Connection c,String text){assertThrows(SQLException.class,()->sql(c,text),text);}
}
