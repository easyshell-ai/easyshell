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
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(22);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1.2.20");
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
        }
    }

    private static int count(java.sql.Statement statement, String sql) throws Exception {
        try (ResultSet rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getInt(1);
        }
    }
}
