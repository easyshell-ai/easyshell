package com.easyshell.server.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ReleasedSchemaBaselineGuardTest {
    private DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:released_guard_" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
    }

    private Flyway flyway(DriverManagerDataSource source) {
        return Flyway.configure().dataSource(source).baselineOnMigrate(true).baselineVersion("1.1.2")
                .callbacks(new ReleasedSchemaBaselineGuard()).cleanDisabled(true).load();
    }

    @Test void unrelatedPartialAndIntermediateSchemasAreRejectedBeforeBusinessDdl() {
        for (String scenario : new String[]{"unrelated", "missing-column", "intermediate"}) {
            var source = source(); var jdbc = new JdbcTemplate(source);
            if (scenario.equals("unrelated")) jdbc.execute("CREATE TABLE unrelated(id BIGINT PRIMARY KEY)");
            else {
                new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
                if (scenario.equals("missing-column")) jdbc.execute("ALTER TABLE sys_user DROP COLUMN password");
                else jdbc.execute("CREATE TABLE host_acl_state(id INT PRIMARY KEY)");
            }
            assertThrows(RuntimeException.class, () -> flyway(source).migrate(), scenario);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name) IN ('workflow','host_identity','lite_setup_state','dispatch_confirmation')", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name)='ai_scheduled_task' AND LOWER(column_name)='execution_user_id'", Integer.class));
        }
    }

    @Test void completeReleasedDatabaseIsAdoptedAndEmptyDatabaseRunsAllCurrentSqlMigrations() {
        var legacy = source();
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(legacy);
        var legacyFlyway = flyway(legacy);
        assertTrue(legacyFlyway.migrate().migrationsExecuted > 0, "Released database must run upgrade migrations");
        assertCurrentMigrationVersions(legacyFlyway);
        assertEquals(1, new JdbcTemplate(legacy).queryForObject("SELECT initialized FROM lite_setup_state", Integer.class));
        var fresh = source();
        var freshFlyway = flyway(fresh);
        assertTrue(freshFlyway.migrate().migrationsExecuted > 0, "Empty database must run baseline and upgrade migrations");
        assertCurrentMigrationVersions(freshFlyway);
        assertEquals(appliedVersions(legacyFlyway), appliedVersions(freshFlyway),
                "Adopted and empty databases must reach the same migration versions");
        assertEquals(0, new JdbcTemplate(fresh).queryForObject("SELECT initialized FROM lite_setup_state", Integer.class));
    }

    private void assertCurrentMigrationVersions(Flyway flyway) {
        flyway.validate();
        assertEquals(0, flyway.info().pending().length, "Every available migration must be applied");
        assertTrue(appliedVersions(flyway).containsAll(List.of("1.1.2", "1.2.30")),
                "Migration history must retain the released baseline and include legacy-team retirement");
        assertEquals(0, flyway.migrate().migrationsExecuted, "Repeated migration must be a no-op");
    }

    private List<String> appliedVersions(Flyway flyway) {
        return Arrays.stream(flyway.info().applied()).map(info -> info.getVersion().toString()).distinct().toList();
    }

    @Test void proofGuardIsNotAllowedByProductionConstructor() {
        var source = source(); var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
        jdbc.execute("CREATE TABLE easyshell_proof_guard(nonce VARCHAR(64))");
        assertThrows(RuntimeException.class, () -> flyway(source).migrate());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                + "AND LOWER(table_name)='workflow'", Integer.class));
    }

    @Test void eachConflictingLiteColumnRefusesBaselineBeforeAnyNewBusinessDdl() {
        for (String column : new String[]{"resource_agent_id", "execution_user_id", "pending_task_id", "execution_task_id",
                "postprocess_state", "postprocess_config_json"}) {
            var source = source(); var jdbc = new JdbcTemplate(source);
            new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
            String table = column.equals("resource_agent_id") ? "ai_chat_session"
                    : column.equals("execution_user_id") ? "ai_scheduled_task" : "ai_inspect_report";
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column
                    + (column.equals("execution_user_id") ? " BIGINT NULL" : " VARCHAR(64) NULL"));
            assertThrows(RuntimeException.class, () -> flyway(source).migrate(), column);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name) IN ('workflow','workflow_version','workflow_run','workflow_node_run',"
                    + "'workflow_approval','workflow_dispatch_approval_binding','host_identity','task_target_snapshot',"
                    + "'task_target_snapshot_item','workflow_run_provenance','workflow_run_provenance_task',"
                    + "'ai_inspect_report_task_binding','agent_enrollment_token','agent_bound_key','agent_key_challenge',"
                    + "'user_refresh_generation','workflow_recovery_run','workflow_recovery_batch','workflow_recovery_member',"
                    + "'lite_setup_state','dispatch_confirmation','resource_ai_agent')", Integer.class), column);
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name)=? AND LOWER(column_name)=?", Integer.class, table, column),
                    "Rejected migration must preserve the pre-existing column");
        }
    }

    @Test void experimentalProvisionTablesAndColumnsCannotBeAdoptedAsReleased112() {
        for (String name : new String[]{"host_provision_attempt", "host_provision_owner", "host_managed_install", "host_provision_confirmation", "archived_at", "active_attempt_id", "latest_attempt_id", "target_revision", "eligible_revision", "inspected_at"}) {
            var source = source(); var jdbc = new JdbcTemplate(source);
            new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
            if (name.startsWith("host_provision_")||name.equals("host_managed_install")) jdbc.execute("CREATE TABLE " + name + "(id INTEGER PRIMARY KEY)");
            else jdbc.execute("ALTER TABLE host_credential ADD COLUMN " + name + " VARCHAR(36)");
            assertThrows(RuntimeException.class, () -> flyway(source).migrate(), name);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() AND LOWER(table_name)='workflow'", Integer.class));
        }
    }

    @Test void preExistingResourceTableCannotBeAdoptedAsReleased112() {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
        jdbc.execute("CREATE TABLE resource_ai_agent(id VARCHAR(64) PRIMARY KEY)");
        assertThrows(RuntimeException.class, () -> flyway(source).migrate());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                + "AND LOWER(table_name)='workflow'", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=SCHEMA() "
                + "AND LOWER(table_name)='ai_chat_session' AND LOWER(column_name)='resource_agent_id'", Integer.class));
    }

    @Test void everyTeamColumnConflictIsRejectedBeforeBaselineBusinessDdl() {
        var columns = java.util.Map.of(
                "ai_chat_session", "mode coordinator_participant_id revision archived_at last_message_seq last_event_seq team_schema_version team_enabled_at runtime_mode",
                "ai_chat_message", "message_seq topic_id kind reply_to_message_id initiator_user_id payload_schema_version payload_json sender_kind sender_user_id sender_participant_id sender_agent_identity_id sender_producer sender_display_name_snapshot provenance_type reception_operation_id source_event_id legacy_message_id work_item_id run_id call_id consultation_call_id");
        columns.forEach((table, names) -> {
            for (String column : names.split(" ")) {
                var source = source();
                var jdbc = new JdbcTemplate(source);
                new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
                jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " VARCHAR(64)");
                assertThrows(RuntimeException.class, () -> flyway(source).migrate(), table + "." + column);
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                        + "AND LOWER(table_name) IN ('workflow','resource_ai_agent','ai_team_identity')", Integer.class));
            }
        });
    }

    @Test void experimentalCallInputBindingRefusesReleasedBaselineBeforeBusinessDdl() {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
        jdbc.execute("CREATE TABLE ai_team_call(id VARCHAR(64) PRIMARY KEY, model_input_id VARCHAR(64))");
        assertThrows(RuntimeException.class, () -> flyway(source).migrate());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                + "AND LOWER(table_name) IN ('workflow','ai_team_model_input')", Integer.class));
    }

    @Test void credentialMetadataExperimentCannotBeAdoptedAsReleasedBaseline() {
        var source = source();
        var jdbc = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
        jdbc.execute("CREATE TABLE ai_team_credential_metadata(config_key VARCHAR(128) PRIMARY KEY)");
        assertThrows(RuntimeException.class, () -> flyway(source).migrate());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                + "AND LOWER(table_name)='workflow'", Integer.class));
    }

    @Test void sendIdentityColumnsCannotBeAdoptedAsReleasedBaseline() {
        for (String column : List.of("target_generation", "bound_required")) {
            var source = source();
            var jdbc = new JdbcTemplate(source);
            new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
            jdbc.execute("ALTER TABLE job ADD COLUMN " + column + " BIGINT");
            assertThrows(RuntimeException.class, () -> flyway(source).migrate(), column);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name)='workflow'", Integer.class));
        }
    }
}
