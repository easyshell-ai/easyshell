package com.easyshell.server.config;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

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

    @Test void completeReleasedDatabaseIsAdoptedAndEmptyDatabaseStillRunsBothSqlMigrations() {
        var legacy = source();
        new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(legacy);
        assertEquals(3, flyway(legacy).migrate().migrationsExecuted);
        assertEquals(1, new JdbcTemplate(legacy).queryForObject("SELECT initialized FROM lite_setup_state", Integer.class));
        var fresh = source();
        assertEquals(4, flyway(fresh).migrate().migrationsExecuted);
        assertEquals(0, new JdbcTemplate(fresh).queryForObject("SELECT initialized FROM lite_setup_state", Integer.class));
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
        for (String column : new String[]{"execution_user_id", "pending_task_id", "execution_task_id",
                "postprocess_state", "postprocess_config_json"}) {
            var source = source(); var jdbc = new JdbcTemplate(source);
            new ResourceDatabasePopulator(new ClassPathResource("db/released-1.1.2.sql")).execute(source);
            String table = column.equals("execution_user_id") ? "ai_scheduled_task" : "ai_inspect_report";
            jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column
                    + (column.equals("execution_user_id") ? " BIGINT NULL" : " VARCHAR(64) NULL"));
            assertThrows(RuntimeException.class, () -> flyway(source).migrate(), column);
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=SCHEMA() "
                    + "AND LOWER(table_name) IN ('workflow','workflow_version','workflow_run','workflow_node_run',"
                    + "'workflow_approval','workflow_dispatch_approval_binding','host_identity','task_target_snapshot',"
                    + "'task_target_snapshot_item','workflow_run_provenance','workflow_run_provenance_task',"
                    + "'ai_inspect_report_task_binding','agent_enrollment_token','agent_bound_key','agent_key_challenge',"
                    + "'user_refresh_generation','workflow_recovery_run','workflow_recovery_batch','workflow_recovery_member',"
                    + "'lite_setup_state','dispatch_confirmation')", Integer.class), column);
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
}
