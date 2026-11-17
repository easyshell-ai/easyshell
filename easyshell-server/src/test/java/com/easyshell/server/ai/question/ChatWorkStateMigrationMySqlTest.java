package com.easyshell.server.ai.question;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in proof on a disposable V32 clone; never point at the live database. */
class ChatWorkStateMigrationMySqlTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "EASYSHELL_WORK_PROOF_URL", matches = "(?s).+")
    void cloneMigratesToV33AndRepeatIsNoop() throws Exception {
        String url = System.getenv("EASYSHELL_WORK_PROOF_URL");
        String user = System.getenv("EASYSHELL_WORK_PROOF_USER");
        String password = System.getenv("EASYSHELL_WORK_PROOF_PASSWORD");
        assertThat(user).isNotBlank();
        assertThat(password).isNotNull();
        var flyway = Flyway.configure().dataSource(url, user, password)
                .locations("classpath:db/migration")
                .cleanDisabled(true).validateOnMigrate(true).baselineOnMigrate(false).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_chat_work_state'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
            }
            try (var rows = statement.executeQuery("SELECT success FROM flyway_schema_history "
                    + "WHERE version='1.2.33'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getBoolean(1)).isTrue();
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_chat_work_state'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(7);
            }
        }
    }
}
