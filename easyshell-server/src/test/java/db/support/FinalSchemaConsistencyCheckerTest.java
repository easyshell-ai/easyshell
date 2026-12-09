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
            }
            var failures=FinalSchemaContract.verifyCurrent(c);
            assertTrue(failures.contains("LEGACY_COLUMN:agent_definitions.max_iterations"));
            assertTrue(failures.contains("UNEXPECTED_TABLE:ai_team_work_item"));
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
