package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FinalSchemaInstallerTest {
    private static final String FINAL_LOCATION = "classpath:db/finalmigration";
    private static final String PREVIEW_LOCATION = "classpath:db/previewmigration";

    @Test void released203UpgradesInOneMigrationAndKeepsExistingData() throws Exception {
        String database = url();
        Flyway.configure().dataSource(database, "sa", "").locations(FINAL_LOCATION).target("1.2.42").load().migrate();
        try (var c = DriverManager.getConnection(database, "sa", "")) {
            sql(c, "INSERT INTO ai_knowledge_base(id,scope,owner_user_id,name) VALUES('personal','USER',41,'Personal notes')");
            sql(c, "INSERT INTO ai_knowledge_entry(id,knowledge_base_id,title,content) VALUES('entry','personal','Note','Retained text')");
            sql(c, "INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,expires_at) "
                    + "VALUES('question','history','ASK','Retained question','{}','PENDING',CURRENT_TIMESTAMP)");
        }
         var current = Flyway.configure().dataSource(database, "sa", "").locations(FINAL_LOCATION).target("1.2.56").load();
        assertEquals(List.of("1.2.56"), Arrays.stream(current.info().pending())
                .map(migration -> migration.getVersion().getVersion()).toList());
        assertEquals(1, current.migrate().migrationsExecuted);
        current.validate();
        assertEquals(0, current.migrate().migrationsExecuted);
        try (var c = DriverManager.getConnection(database, "sa", "")) {
            assertEquals("SHARED", scalar(c, "SELECT scope FROM ai_knowledge_base WHERE id='personal'"));
            assertFalse(JdbcSchemaSupport.tableExists(c, "ai_extension_grant"));
            assertFalse(JdbcSchemaSupport.tableExists(c, "ai_knowledge_base_agent"));
            assertEquals("Retained text", scalar(c, "SELECT content FROM ai_knowledge_entry WHERE id='entry'"));
            assertEquals("Retained question", scalar(c, "SELECT question_text FROM ai_chat_question WHERE id='question'"));
            assertNull(scalar(c, "SELECT requested_by FROM ai_chat_question WHERE id='question'"));
            sql(c, "INSERT INTO ai_knowledge_base(id,scope,owner_user_id,name) VALUES('shared','SHARED',41,'Shared notes')");
            reject(c, "UPDATE ai_knowledge_base SET scope='unexpected' WHERE id='shared'");
            assertEquals("1", scalar(c, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                    + "AND table_name='ai_mcp_invocation' AND column_name='endpoint'"));
        }
    }

    @Test void emptyAndReleasedUpgradeProduceSameSchemaWithoutTeamOrBudgets() throws Exception {
        String empty=url(), released=url();
        migrate(empty,false);
        try(var c=DriverManager.getConnection(released,"sa","")) {
            // Released fixtures exclude setup singleton, which was not in the shipped schema.
            FinalSchemaInstaller.installReleasedBaseline(c);
            sql(c,"DROP TABLE lite_setup_state");
            sql(c,"INSERT INTO sys_user(id,status,role,username,password) VALUES(41,1,'USER','retained','hash')");
            sql(c,"INSERT INTO agent(id,ip,hostname,status) VALUES('host','127.0.0.1','retained-host',1)");
            sql(c,"INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('history',41,'retained',1)");
            sql(c,"INSERT INTO ai_chat_message(session_id,role,content) VALUES('history','assistant','retained answer')");
        }
        migrate(released,true);
        try(var a=DriverManager.getConnection(empty,"sa","");var b=DriverManager.getConnection(released,"sa","")) {
            Set<String> expected;
            try(var in=FinalSchemaInstaller.class.getResourceAsStream("/db/final-schema/tables.txt")) {
                assertNotNull(in);
                 expected=new TreeSet<>(new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).lines().filter(s->!s.isBlank()).toList());
             }
              expected.addAll(Set.of("host_facts_run", "host_facts_section"));
              expected.addAll(FinalSchemaContract.RULE_TABLES);
            Set<String> actual=new TreeSet<>();
            try(var s=a.createStatement();var r=s.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema=SCHEMA() AND table_name<>'flyway_schema_history'")){while(r.next())actual.add(r.getString(1));}
            assertTrue(expected.containsAll(Set.of("ai_chat_context_state", "ai_chat_context_revision",
                    "ai_chat_context_entry", "ai_chat_context_fork_key",
                    "host_security_scan", "host_security_scan_target", "host_security_finding",
                    "host_security_notification", "host_security_observation", "host_security_state_event",
                    "host_security_script_version", "host_security_script_attempt",
                    "host_security_report", "ai_chat_subagent_notification",
                    "cluster_custom_field", "cluster_agent_field")));
            assertEquals(expected,actual);
            assertEquals(inventory(a),inventory(b));
            for(String item:inventory(a))assertFalse(item.contains("ai_team_")||item.contains("budget")||item.contains("max_iterations"),item);
            assertEquals("retained answer",scalar(b,"SELECT content FROM ai_chat_message WHERE session_id='history'"));
            assertNull(scalar(b,"SELECT server_target_refs_json FROM ai_chat_message WHERE session_id='history'"));
            sql(a,"INSERT INTO sys_user(id,status,role,username,password) VALUES(41,1,'USER','refs-user','hash')");
            sql(a,"INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('refs',41,'refs',1)");
            sql(a,"INSERT INTO ai_chat_message(session_id,role,content,server_target_refs_json) VALUES('refs','user','empty selection','[]')");
            assertEquals("[]",scalar(a,"SELECT server_target_refs_json FROM ai_chat_message WHERE session_id='refs'"));
            assertEquals("41",scalar(b,"SELECT user_id FROM user_refresh_generation"));
            assertEquals("1",scalar(b,"SELECT generation FROM host_identity WHERE agent_id='host'"));
            assertEquals("legacy",scalar(b,"SELECT ip_source FROM agent WHERE id='host'"));
        }
        assertEquals(0,Flyway.configure().dataSource(released,"sa","").locations("classpath:db/finalmigration").load().migrate().migrationsExecuted);
    }

    @Test void candidateChainIsNotDiscoveredByProductionLocation() {
        var candidate=Flyway.configure().dataSource(url(),"sa","").locations("classpath:db/finalmigration").load().info().all();
        assertTrue(Arrays.stream(candidate).anyMatch(m -> m.getDescription().equals("chat context branches")));
        assertTrue(Arrays.stream(candidate).anyMatch(m->m.getDescription().equals("workspace final schema")));
        var production=Flyway.configure().dataSource(url(),"sa","").locations("classpath:db/migration").load().info().all();
        assertTrue(Arrays.stream(production).noneMatch(m->m.getDescription().equals("workspace final schema")));
    }

    @Test void demoHistoryWithNullChecksumsUpgradesWithoutRewritingAppliedMigrations() throws Exception {
        String database = url();
        var previous = Flyway.configure().dataSource(database, "sa", "")
                .locations(FINAL_LOCATION, PREVIEW_LOCATION).target("1.2.48").cleanDisabled(true).load();
        previous.migrate();
        var history = new org.springframework.jdbc.core.JdbcTemplate(
                new org.springframework.jdbc.datasource.DriverManagerDataSource(database, "sa", ""));
        String oldMigrations = "SELECT * FROM flyway_schema_history WHERE version IN ('1.2.47','1.2.48') ORDER BY version";
        var previousRows = history.queryForList(oldMigrations);
        assertEquals(2, previousRows.size());
        assertTrue(previousRows.stream().allMatch(row -> row.get("checksum") == null));
        var current = Flyway.configure().dataSource(database, "sa", "")
                .locations(FINAL_LOCATION, PREVIEW_LOCATION).cleanDisabled(true).load();
        assertTrue(current.migrate().migrationsExecuted > 0);
        current.validate();
        assertEquals(0, current.migrate().migrationsExecuted);
        assertEquals(previousRows, history.queryForList(oldMigrations));
        try (var connection = DriverManager.getConnection(database, "sa", "")) {
            assertEquals("1", scalar(connection, "SELECT COUNT(*) FROM flyway_schema_history "
                    + "WHERE version='1.2.51' AND checksum IS NOT NULL AND success=TRUE"));
        }
    }

    @Test void finalValidationRejectsColumnWithSimilarName() throws Exception {
        String database = url();
        var chain = Flyway.configure().dataSource(database, "sa", "").locations(FINAL_LOCATION, PREVIEW_LOCATION);
        chain.target("1.2.48").load().migrate();
        try (var connection = DriverManager.getConnection(database, "sa", "")) {
            sql(connection, "ALTER TABLE host_security_scan RENAME COLUMN ai_summary TO aiXsummary");
        }
        var validator = Flyway.configure().dataSource(database, "sa", "")
                .locations(FINAL_LOCATION, PREVIEW_LOCATION).load();
        var failure = assertThrows(org.flywaydb.core.api.FlywayException.class, validator::migrate);
        org.assertj.core.api.Assertions.assertThat(failure)
                .hasStackTraceContaining("HOST_INVESTIGATION_SCHEMA_MISSING_COLUMN: host_security_scan.ai_summary");
    }

    @Test void finalResourceAndSendEvidenceCannotBeReopenedOrDeleted() throws Exception {
        String url=url();migrate(url,false);
        try(var c=DriverManager.getConnection(url,"sa","")) {
            String digest="a".repeat(64);
            sql(c,"INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES('call','"+digest+"','STARTED')");
            reject(c,"UPDATE ai_resource_tool_call SET intent_digest='"+"b".repeat(64)+"' WHERE invocation_id='call'");
            reject(c,"DELETE FROM ai_resource_tool_call");
            reject(c,"INSERT INTO ai_resource_tool_call(invocation_id,intent_digest,state) VALUES('call','"+digest+"','STARTED')");
            sql(c,"UPDATE ai_resource_tool_call SET state='SUCCEEDED',result_text='retained' WHERE invocation_id='call'");
            reject(c,"UPDATE ai_resource_tool_call SET state='STARTED',result_text=NULL");
            reject(c,"UPDATE ai_resource_tool_call SET result_text='forged'");
            sql(c,"INSERT INTO task(id,name,status,timeout_seconds) VALUES('task','retained',0,30)");
            sql(c,"INSERT INTO task_target_snapshot VALUES('task',1,0)");
            sql(c,"INSERT INTO task_target_snapshot_item VALUES('task','host',1)");
            sql(c,"UPDATE task_target_snapshot SET completed=1 WHERE task_id='task'");
            reject(c,"DELETE FROM task_target_snapshot_item");
            sql(c,"INSERT INTO job(id,task_id,agent_id,status,target_generation,bound_required) VALUES('job','task','host',0,1,TRUE)");
            sql(c,"INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,state,started_at,lease_until) VALUES('job','attempt','task','host',1,'connection','BOUND','SEND_STARTED',TIMESTAMP '2026-01-01 00:00:00',TIMESTAMP '2026-01-01 00:01:00')");
            sql(c,"UPDATE job_send_attempt SET state='UNKNOWN'");
            reject(c,"UPDATE job_send_attempt SET state='SEND_STARTED'");
            reject(c,"DELETE FROM job_send_attempt");
        }
    }

    @Test void intermediateDatabaseIsRefusedBeforeFinalDdl() throws Exception {
        try(var c=DriverManager.getConnection(url(),"sa","")) {
            FinalSchemaInstaller.installReleasedBaseline(c);
            sql(c,"CREATE TABLE ai_team_work_item(id varchar PRIMARY KEY)");
            assertThrows(SQLException.class,()->FinalSchemaInstaller.installFinal(c));
            assertFalse(inventory(c).stream().anyMatch(s->s.startsWith("workflow.")));
        }
    }

    private static String url(){return "jdbc:h2:mem:final_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";}
    private static void migrate(String url,boolean baseline){Flyway.configure().dataSource(url,"sa","").locations("classpath:db/finalmigration").baselineVersion("1.1.2").baselineOnMigrate(baseline).load().migrate();}
    private static SortedSet<String> inventory(Connection c)throws SQLException {
        SortedSet<String> result=new TreeSet<>();
        try(var s=c.createStatement();var r=s.executeQuery("SELECT table_name,column_name,data_type,is_nullable,column_default FROM information_schema.columns WHERE table_schema=SCHEMA() AND table_name<>'flyway_schema_history'")) {
            while(r.next())result.add(r.getString(1)+"."+r.getString(2)+":"+r.getString(3)+":"+r.getString(4)+":"+r.getString(5));
        }
        for(String query:List.of("SELECT constraint_name,constraint_type FROM information_schema.table_constraints WHERE constraint_schema=SCHEMA() AND table_name<>'flyway_schema_history'","SELECT constraint_name,check_clause FROM information_schema.check_constraints WHERE constraint_schema=SCHEMA()","SELECT trigger_name,java_class FROM information_schema.triggers WHERE trigger_schema=SCHEMA()"))
            try(var s=c.createStatement();var r=s.executeQuery(query)){while(r.next())result.add(r.getString(1)+":"+r.getString(2));}
        // Unnamed keys get generated names; compare actual key/index/FK structure instead.
        result.removeIf(s->s.startsWith("CONSTRAINT_")||s.startsWith("constraint_"));
        List<String> tables=new ArrayList<>();
        try(var r=c.getMetaData().getTables(null,"public","%",new String[]{"TABLE"})){while(r.next())if(!r.getString("TABLE_NAME").equals("flyway_schema_history"))tables.add(r.getString("TABLE_NAME"));}
        for(String table:tables) {
            try(var r=c.getMetaData().getPrimaryKeys(null,"public",table)){while(r.next())result.add("PK:"+table+":"+r.getShort("KEY_SEQ")+":"+r.getString("COLUMN_NAME"));}
            try(var r=c.getMetaData().getImportedKeys(null,"public",table)){while(r.next())result.add("FK:"+table+":"+r.getString("FKCOLUMN_NAME")+":"+r.getString("PKTABLE_NAME")+":"+r.getString("PKCOLUMN_NAME")+":"+r.getShort("UPDATE_RULE")+":"+r.getShort("DELETE_RULE"));}
            try(var r=c.getMetaData().getIndexInfo(null,"public",table,false,false)){while(r.next())result.add("INDEX:"+table+":"+r.getBoolean("NON_UNIQUE")+":"+r.getShort("ORDINAL_POSITION")+":"+r.getString("COLUMN_NAME"));}
        }
        return result;
    }
    private static String scalar(Connection c,String text)throws SQLException {try(var s=c.createStatement();var r=s.executeQuery(text)){assertTrue(r.next());return r.getString(1);}}
    private static void sql(Connection c,String text)throws SQLException {try(var s=c.createStatement()){s.execute(text);}}
    private static void reject(Connection c,String text){assertThrows(SQLException.class,()->sql(c,text));}
}
