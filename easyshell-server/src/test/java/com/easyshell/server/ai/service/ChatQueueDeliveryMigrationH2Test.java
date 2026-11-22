package com.easyshell.server.ai.service;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the SQL migration, not just the shared schema helper: rows written before
 * V1_2_50 are backfilled to queue and later inserts inherit the queue default.
 */
@DisplayName("V1_2_50 chat queue delivery migration")
class ChatQueueDeliveryMigrationH2Test {
    private static final String URL = "jdbc:h2:mem:queue_delivery_migration_" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";

    @Test
    void migrationBackfillsExistingRowsAndDefaultsNewRowsToQueue() throws Exception {
        var before = Flyway.configure().dataSource(URL, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.49")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isPositive();
        assertThat(before.info().current().getVersion().getVersion()).isEqualTo("1.2.49");

        try (var connection = DriverManager.getConnection(URL, "sa", "");
             var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO ai_chat_queued_message"
                    + "(session_id,user_id,source_ip,request_json,state) "
                    + "VALUES ('chat_legacy',7,'127.0.0.1','{}','PENDING')");
        }

        var after = Flyway.configure().dataSource(URL, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.50")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.50");
        assertThat(after.migrate().migrationsExecuted).isZero();

        try (var connection = DriverManager.getConnection(URL, "sa", "");
             var statement = connection.createStatement()) {
            try (var row = statement.executeQuery("SELECT delivery FROM ai_chat_queued_message "
                    + "WHERE session_id='chat_legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("queue");
                assertThat(row.next()).isFalse();
            }
            statement.executeUpdate("INSERT INTO ai_chat_queued_message"
                    + "(session_id,user_id,source_ip,request_json,state) "
                    + "VALUES ('chat_new',7,'127.0.0.1','{}','PENDING')");
            try (var row = statement.executeQuery("SELECT delivery FROM ai_chat_queued_message "
                    + "WHERE session_id='chat_new'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("queue");
                assertThat(row.next()).isFalse();
            }
            try (var row = statement.executeQuery("SELECT is_nullable, column_default "
                    + "FROM information_schema.columns WHERE table_name='ai_chat_queued_message' "
                    + "AND column_name='delivery'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("NO");
                assertThat(row.getString(2)).contains("queue");
                assertThat(row.next()).isFalse();
            }
        }
    }
}
