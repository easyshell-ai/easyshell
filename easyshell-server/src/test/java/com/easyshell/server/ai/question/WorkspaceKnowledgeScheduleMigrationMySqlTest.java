package com.easyshell.server.ai.question;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in proof on a disposable V35 clone; never point at the live database. */
class WorkspaceKnowledgeScheduleMigrationMySqlTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_KNOWLEDGE_PROOF_URL", matches = "(?s).+")
    void cloneMigratesToV41AndRepeatIsNoop() throws Exception {
        String url = System.getenv("EASYSHELL_KNOWLEDGE_PROOF_URL");
        String user = System.getenv("EASYSHELL_KNOWLEDGE_PROOF_USER");
        String password = System.getenv("EASYSHELL_KNOWLEDGE_PROOF_PASSWORD");
        assertThat(user).isNotBlank();
        assertThat(password).isNotNull();
        var flyway = Flyway.configure().dataSource(url, user, password)
                .locations("classpath:db/migration")
                .cleanDisabled(true).validateOnMigrate(true).baselineOnMigrate(false).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(6);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            for (String version : new String[]{"1.2.36", "1.2.37", "1.2.38", "1.2.39", "1.2.40", "1.2.41"}) {
                try (var rows = statement.executeQuery("SELECT success FROM flyway_schema_history WHERE version='" + version + "'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getBoolean(1)).isTrue();
                }
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_name IN ('ai_project_knowledge','ai_session_knowledge_pin','ai_schedule_occurrence','ai_session_goal','ai_chat_review','ai_multirun_group','ai_multirun_lane','ai_chat_source_context','ai_chat_session_todo','ai_chat_run_stats')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(10);
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_scheduled_task' AND column_name='time_zone'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
            }
        }
    }
}
