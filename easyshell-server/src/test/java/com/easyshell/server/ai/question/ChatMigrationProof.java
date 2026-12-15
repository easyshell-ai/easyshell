package com.easyshell.server.ai.question;

import org.flywaydb.core.Flyway;

import static org.assertj.core.api.Assertions.assertThat;

final class ChatMigrationProof {
    private ChatMigrationProof() {}

    static void migrate(String url, String user, String password, String from, String to, int expectedCount) {
        assertThat(user).isNotBlank();
        assertThat(password).isNotNull();
        var flyway = Flyway.configure().dataSource(url, user, password)
                .locations("classpath:db/migration").target(to)
                .cleanDisabled(true).validateOnMigrate(true).baselineOnMigrate(false).load();
        // Reject the wrong clone before applying any migrations.
        var current = flyway.info().current();
        assertThat(current).isNotNull();
        assertThat(current.getVersion().toString()).isEqualTo(from);
        var first = flyway.migrate();
        assertThat(first.success).isTrue();
        assertThat(first.migrationsExecuted).isEqualTo(expectedCount);
        assertThat(flyway.info().current().getVersion().toString()).isEqualTo(to);
        var second = flyway.migrate();
        assertThat(second.success).isTrue();
        assertThat(second.migrationsExecuted).isZero();
        flyway.validate();
    }
}
