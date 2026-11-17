package com.easyshell.server.ai.question;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in proof on a disposable clone of the actual V31 database. The URL must point at a
 * dedicated clone, never the live test database. This test does not clean or repair history.
 */
class ChatQuestionMigrationMySqlTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_QUESTION_PROOF_URL", matches = "(?s).+")
    void cloneMigratesToV32AndRepeatIsNoop() throws Exception {
        String url = System.getenv("EASYSHELL_QUESTION_PROOF_URL");
        String user = System.getenv("EASYSHELL_QUESTION_PROOF_USER");
        String password = System.getenv("EASYSHELL_QUESTION_PROOF_PASSWORD");
        assertThat(user).isNotBlank();
        assertThat(password).isNotNull();
        var flyway = Flyway.configure().dataSource(url, user, password)
                .locations("classpath:db/migration")
                .cleanDisabled(true).validateOnMigrate(true).baselineOnMigrate(false).load();
        var first = flyway.migrate();
        assertThat(first.success).isTrue();
        assertThat(first.migrationsExecuted).isEqualTo(1);
        var second = flyway.migrate();
        assertThat(second.success).isTrue();
        assertThat(second.migrationsExecuted).isZero();
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_chat_question'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
            }
            try (var rows = statement.executeQuery("SELECT success FROM flyway_schema_history "
                    + "WHERE version='1.2.32'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isTrue();
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_chat_question'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(13);
            }
        }
    }
}
