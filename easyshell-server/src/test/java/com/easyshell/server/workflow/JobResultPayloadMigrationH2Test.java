package com.easyshell.server.workflow;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** H-2 adds nullable payload columns to both job and its authoritative send attempt. */
@DisplayName("H-2 job result payload migration — legacy and final chains")
class JobResultPayloadMigrationH2Test {

    @Test
    @DisplayName("legacy V1_2_52 upgrades from 1.2.51 and is idempotent")
    void legacyChainAddsPayloadColumns() throws Exception {
        String url = url("legacy");
        var before = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.51").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isPositive();
        assertThat(before.info().current().getVersion().getVersion()).isEqualTo("1.2.51");
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columnNullable(connection, "job", "result_payload")).isNull();
            assertThat(columnNullable(connection, "job_send_attempt", "result_payload")).isNull();
        }

        var after = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration").target("1.2.52")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.52");
        assertThat(after.migrate().migrationsExecuted).isZero();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columnNullable(connection, "job", "result_payload")).isEqualTo("YES");
            assertThat(columnNullable(connection, "job_send_attempt", "result_payload")).isEqualTo("YES");
        }
    }

    @Test
    @DisplayName("final V1_2_22 adds the same nullable columns")
    void finalChainAddsPayloadColumns() throws Exception {
        String url = url("final");
        var flyway = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.22")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(24);
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("1.2.22");
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columnNullable(connection, "job", "result_payload")).isEqualTo("YES");
            assertThat(columnNullable(connection, "job_send_attempt", "result_payload")).isEqualTo("YES");
        }
    }

    private static String columnNullable(Connection connection, String table, String column) throws Exception {
        try (var statement = connection.prepareStatement(
                "SELECT is_nullable FROM information_schema.columns WHERE table_name=? AND column_name=?")) {
            statement.setString(1, table.toLowerCase(java.util.Locale.ROOT));
            statement.setString(2, column.toLowerCase(java.util.Locale.ROOT));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:job_result_payload_" + suffix + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }
}
