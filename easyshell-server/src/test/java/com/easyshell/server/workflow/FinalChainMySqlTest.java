package com.easyshell.server.workflow;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;
import java.sql.ResultSet;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in empty-schema rehearsal of the final production chain; never point at a real deployment. */
class FinalChainMySqlTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_FINAL_PROOF_URL", matches = "(?s).+")
    void finalChainMigratesFromReleasedBaselineAndRepeatsAsNoop() throws Exception {
        String url = System.getenv("EASYSHELL_FINAL_PROOF_URL");
        String user = System.getenv("EASYSHELL_FINAL_PROOF_USER");
        String password = System.getenv("EASYSHELL_FINAL_PROOF_PASSWORD");
        assertThat(user).isNotBlank();
        var flyway = Flyway.configure().dataSource(url, user, password)
                .locations("classpath:db/finalmigration")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(24);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1.2.22");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_schedule_occurrence'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_source_context'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_session_todo'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_run_stats'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_queued_message'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_provider_connection'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_provider_model'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name LIKE 'ai_team%'")).isZero();
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_work_state' AND column_name='last_viewed_message_id'")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='ai_chat_queued_message' AND column_name='delivery' "
                    + "AND is_nullable='NO' AND column_default IS NOT NULL")).isEqualTo(1);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('host_security_scan','host_security_scan_target','host_security_finding',"
                    + "'host_security_observation','host_security_state_event')")).isEqualTo(5);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_finding' AND column_name IN "
                    + "('fingerprint','version','first_seen_at','last_seen_at','accepted_until','created_by')")).isEqualTo(6);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() "
                    + "AND table_name IN ('job','job_send_attempt') AND column_name='result_payload' "
                    + "AND data_type='mediumtext' AND is_nullable='YES'")).isEqualTo(2);
            assertThat(count(statement, "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() "
                    + "AND table_name='host_security_finding' AND index_name='uk_hs_finding_generation_fingerprint' "
                    + "AND non_unique=0")).isEqualTo(3);
        }
    }

    private static int count(java.sql.Statement statement, String sql) throws Exception {
        try (ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }
}
