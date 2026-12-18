package db.support;

import com.easyshell.server.config.schema.FinalSchemaConsistencyChecker;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.sql.*;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class FinalSchemaConsistencyCheckerTest {
    @Test void finalCheckerOnlyRegistersInExplicitProfile()throws Exception {
        var ds=dataSource();
        migrateFinal(ds);
        try(var context=context(ds,false,Map.of())){assertTrue(context.getBeansOfType(FinalSchemaConsistencyChecker.class).isEmpty());}
        try(var context=context(ds,true,Map.of())){context.getBean(FinalSchemaConsistencyChecker.class).run(null);}
        try(var context=context(ds,true,Map.of())) {
            context.getEnvironment().addActiveProfile("legacy-team");
            assertThrows(IllegalStateException.class,()->context.getBean(FinalSchemaConsistencyChecker.class).run(null));
        }
    }
    @Test void checkerRejectsReintroducedLegacyMappingColumnsAndTables()throws Exception {
        var ds=dataSource();
        migrateFinal(ds);
        try(var c=ds.getConnection()) {
            try(var s=c.createStatement()) {
                s.execute("ALTER TABLE agent_definitions ADD max_iterations INTEGER DEFAULT 15");
                s.execute("CREATE TABLE ai_team_work_item(id varchar PRIMARY KEY)");
                s.execute("ALTER TABLE cluster DROP COLUMN appearance_color");
                s.execute("ALTER TABLE host_batch_target DROP COLUMN reference_id");
                s.execute("ALTER TABLE monitor_subscription DROP COLUMN authorized_metric");
                s.execute("ALTER TABLE ai_ops_plan ADD COLUMN wake_after_run_id BIGINT");
                s.execute("ALTER TABLE ai_ops_plan ALTER COLUMN approval_revision SET DEFAULT 7");
                s.execute("ALTER TABLE ai_chat_business_draft DROP CONSTRAINT uk_business_draft_ordinal");
                s.execute("ALTER TABLE ai_ops_plan_submission DROP CONSTRAINT uk_ai_ops_plan_submission_plan");
                s.execute("ALTER TABLE ai_session_approval DROP COLUMN scan_id");
                s.execute("ALTER TABLE ai_mcp_session_consent DROP COLUMN updated_at");
                s.execute("DELETE FROM ai_ops_repair_consent_cutover");
                s.execute("DROP INDEX idx_monitor_run_evaluation_order");
                s.execute("CREATE INDEX idx_monitor_run_evaluation_order ON monitor_probe_run(evaluation_state, id)");
                s.execute("ALTER TABLE monitor_delivery DROP CONSTRAINT uq_monitor_delivery_edge");
                s.execute("ALTER TABLE monitor_delivery ADD CONSTRAINT uq_monitor_delivery_edge "
                        + "UNIQUE (subscription_id, subscription_version, episode, edge)");
                s.execute("ALTER TABLE ai_scheduled_task MODIFY COLUMN target_ids VARCHAR(1024) NOT NULL");
                s.execute("ALTER TABLE ai_schedule_occurrence DROP CONSTRAINT uk_schedule_occurrence_active");
                s.execute("ALTER TABLE ai_schedule_wave DROP COLUMN deadline");
                s.execute("ALTER TABLE ai_chat_session DROP COLUMN review_incident_ref");
                s.execute("ALTER TABLE ai_chat_attachment DROP COLUMN extracted_text");
                s.execute("ALTER TABLE ai_chat_scan_action DROP CONSTRAINT uk_chat_scan_step");
                s.execute("ALTER TABLE ai_chat_human_turn DROP CONSTRAINT uk_human_turn_submission");
                s.execute("ALTER TABLE ai_knowledge_connector DROP COLUMN sealed_secret");
                s.execute("ALTER TABLE monitor_probe DROP COLUMN raw_metric_pruned_through");
                s.execute("DROP INDEX idx_chat_evidence_run");
                s.execute("DROP INDEX idx_air_postprocess_state_id");
                s.execute("CREATE INDEX idx_air_postprocess_state_id ON ai_inspect_report(id,postprocess_state)");
            }
            var failures=FinalSchemaContract.verifyCurrent(c);
            assertTrue(failures.contains("LEGACY_COLUMN:agent_definitions.max_iterations"));
            assertTrue(failures.contains("UNEXPECTED_TABLE:ai_team_work_item"));
            assertTrue(failures.contains("MISSING_COLUMN:cluster.appearance_color"));
            assertTrue(failures.contains("MISSING_COLUMN:host_batch_target.reference_id"));
            assertTrue(failures.contains("MISSING_COLUMN:monitor_subscription.authorized_metric"));
            assertTrue(failures.contains("UNEXPECTED_COLUMN:ai_ops_plan.wake_after_run_id"));
            assertTrue(failures.contains("INVALID_COLUMN:ai_ops_plan.approval_revision"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:ai_chat_business_draft.actor_id,submission_digest,step_ordinal"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:ai_ops_plan_submission.plan_id"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_session_approval.scan_id"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_mcp_session_consent.updated_at"));
            assertTrue(failures.contains("INVALID_SINGLETON:ai_ops_repair_consent_cutover"));
            assertTrue(failures.contains("MISSING_INDEX:monitor_probe_run.idx_monitor_run_evaluation_order"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:monitor_delivery.subscription_id,binding_revision,episode,edge"));
            assertTrue(failures.contains("INVALID_COLUMN:ai_scheduled_task.target_ids"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:ai_schedule_occurrence.active_schedule_id"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_schedule_wave.deadline"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_chat_session.review_incident_ref"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_chat_attachment.extracted_text"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:ai_chat_scan_action.actor_id,submission_digest,step_key"));
            assertTrue(failures.contains("MISSING_UNIQUE_SLOT:ai_chat_human_turn.actor_id,submission_digest"));
            assertTrue(failures.contains("MISSING_COLUMN:ai_knowledge_connector.sealed_secret"));
            assertTrue(failures.contains("MISSING_COLUMN:monitor_probe.raw_metric_pruned_through"));
            assertTrue(failures.contains("MISSING_INDEX:ai_chat_evidence_ref.idx_chat_evidence_run"));
            assertTrue(failures.contains("MISSING_INDEX:ai_inspect_report.idx_air_postprocess_state_id"));
            try(var s=c.createStatement()){s.execute("ALTER TABLE ai_chat_message DROP COLUMN process_data");}
            assertTrue(FinalSchemaContract.verifyCurrent(c).contains("MISSING_COLUMN:ai_chat_message.process_data"));
            try(var s=c.createStatement()){s.execute("DROP TABLE host_security_state_event");}
            assertTrue(FinalSchemaContract.verifyCurrent(c).contains("MISSING_TABLE:host_security_state_event"));
        }
        try(var context=context(ds,true,Map.of())) {
            var failure=assertThrows(IllegalStateException.class,()->context.getBean(FinalSchemaConsistencyChecker.class).run(null));
            assertTrue(failure.getMessage().startsWith("FINAL_SCHEMA_CONTRACT:"));
            assertTrue(failure.getMessage().contains("UNEXPECTED_TABLE:ai_team_work_item"));
            assertTrue(failure.getMessage().contains("MISSING_COLUMN:ai_chat_message.process_data"));
            assertTrue(failure.getMessage().contains("MISSING_TABLE:host_security_state_event"));
        }
    }
    @Test void submissionHasExactV28DefinitionAndCompositeKey()throws Exception {
        var ds=dataSource();
        try(var c=ds.getConnection()) {
            FinalSchemaInstaller.installReleasedBaseline(c);FinalSchemaInstaller.installFinal(c);
            String candidate;
            try(var in=FinalSchemaInstaller.class.getResourceAsStream("/db/final-schema/chat.sql")){assertNotNull(in);candidate=new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}
            String original;
            try(var in=FinalSchemaInstaller.class.getResourceAsStream("/db/migration/V1_2_28__chat_submission_idempotency.sql")){assertNotNull(in);original=new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}
            int start=candidate.indexOf("CREATE TABLE ai_chat_submission"); int end=candidate.indexOf(";",start)+1;
            assertEquals(original.substring(original.indexOf("CREATE TABLE")).trim(),candidate.substring(start,end).trim());
            try(var s=c.createStatement()) {
                s.execute("INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state) VALUES(1,'key','request','UNKNOWN')");
                assertThrows(SQLException.class,()->s.execute("INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state) VALUES(1,'key','other','UNKNOWN')"));
                assertThrows(SQLException.class,()->s.execute("UPDATE ai_chat_submission SET state='ASSOCIATED'"));
                s.execute("UPDATE ai_chat_submission SET state='ASSOCIATED',run_id='run',session_id='session'");
            }
        }
    }
    @Test void shellUpgradePreservesLegacyRowsAndRemovesCallPreviewsWithTheSession() throws Exception {
        var ds = dataSource();
        Flyway.configure().dataSource(ds).locations("classpath:db/finalmigration")
                .baselineVersion("1.1.2").baselineOnMigrate(true).target("1.2.56").load().migrate();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('legacy',1,'Legacy chat',1)");
        jdbc.update("""
                INSERT INTO ai_chat_message(session_id,role,content,process_data)
                VALUES('legacy','assistant','Recorded shell call','{"serverSegments":[]}')
                """);
        jdbc.update("""
                INSERT INTO ai_iteration_message(session_id,iteration,role,tool_name)
                VALUES('legacy',1,'tool_call','executeScript')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES('old','legacy',1,'origin','MAIN','QUESTION','q-old','provider-call','askUser',
                    'RESUMED','fixture',CURRENT_TIMESTAMP)
                """);

        migrateFinal(ds);

        assertEquals("Recorded shell call", jdbc.queryForObject(
                "SELECT content FROM ai_chat_message WHERE session_id='legacy'", String.class));
        assertNull(jdbc.queryForObject(
                "SELECT invocation_id FROM ai_iteration_message WHERE session_id='legacy'", String.class));
        assertEquals("RESUMED", jdbc.queryForObject("SELECT state FROM ai_chat_continuation WHERE id='old'", String.class));
        assertNull(jdbc.queryForObject("SELECT successor_run_id FROM ai_chat_continuation WHERE id='old'", String.class));
        jdbc.update("""
                INSERT INTO ai_chat_shell_invocation(invocation_id,session_id,actor_user_id,origin_run_id,
                    tool_name,command_preview) VALUES('test-call','legacy',1,'origin','executeScript','printf example')
                """);
        jdbc.update("DELETE FROM ai_chat_session WHERE id='legacy'");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_shell_invocation", Integer.class));
    }

    private static void migrateFinal(DriverManagerDataSource ds){
        Flyway.configure().dataSource(ds).locations("classpath:db/finalmigration")
                .baselineVersion("1.1.2").baselineOnMigrate(true).load().migrate();
    }
    private static DriverManagerDataSource dataSource(){var ds=new DriverManagerDataSource();ds.setUrl("jdbc:h2:mem:checker_"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");ds.setUsername("sa");return ds;}
    private static AnnotationConfigApplicationContext context(DriverManagerDataSource ds,boolean active,Map<String,Object> properties) {
        var context=new AnnotationConfigApplicationContext();
        if(active)context.getEnvironment().setActiveProfiles("workspace-final");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",properties));
        context.registerBean(javax.sql.DataSource.class,()->ds);
        context.register(FinalSchemaConsistencyChecker.class);
        context.refresh();return context;
    }
}
