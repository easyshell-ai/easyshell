package com.easyshell.server.hostsecurity;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Proves both chains install the H-3B notification outbox and waiting-expiry states. */
@DisplayName("H-3B notification migration — legacy and final chains")
class HostSecurityNotificationMigrationH2Test {

    private static final List<String> NOTIFICATION_COLUMNS = List.of(
            "attempt", "channel", "created_at", "dedupe_key", "event_id", "event_type",
            "finding_id", "id", "last_error", "scan_id", "sent_at", "severity", "status");

    @Test
    @DisplayName("legacy V1_2_55 adds the outbox and accepts WAITING_EXPIRED/PARTIAL occurrences")
    void legacyChainAddsNotificationOutbox() throws Exception {
        String url = url("legacy");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .target("1.2.54").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        var after = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .target("1.2.55").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.55");
        assertThat(after.migrate().migrationsExecuted).isZero();

        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columns(connection, "host_security_notification"))
                    .containsExactlyElementsOf(NOTIFICATION_COLUMNS);
            assertThat(uniqueKeyColumns(connection, "host_security_notification"))
                    .containsValue(List.of("DEDUPE_KEY", "CHANNEL"));

            connection.createStatement().execute("INSERT INTO host_security_notification"
                    + "(event_id,severity,event_type,channel,dedupe_key,status,attempt) "
                    + "VALUES('finding:1:new','HIGH','FINDING_NEW','telegram','finding:1:new','DELIVERED',1)");
            assertThatThrownBy(() -> connection.createStatement().execute(
                    "INSERT INTO host_security_notification"
                            + "(event_id,severity,event_type,channel,dedupe_key,status,attempt) "
                            + "VALUES('replay','HIGH','FINDING_NEW','telegram','finding:1:new','DELIVERED',1)"))
                    .isInstanceOf(java.sql.SQLException.class);

            connection.createStatement().execute("INSERT INTO ai_schedule_occurrence"
                    + "(id,scheduled_task_id,slot_key,state) VALUES('occ-wait','5','security:5:1:v1','WAITING_EXPIRED')");
            connection.createStatement().execute("INSERT INTO ai_schedule_occurrence"
                    + "(id,scheduled_task_id,slot_key,state) VALUES('occ-partial','5','security:5:2:v1','PARTIAL')");
        }
    }

    @Test
    @DisplayName("final V1_2_25 installs exactly the same notification schema")
    void finalChainMatchesLegacySchema() throws Exception {
        String finalUrl = url("final");
        var before = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.24")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isEqualTo(26);

        var finalFlyway = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.25")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(finalFlyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(finalFlyway.info().current().getVersion().getVersion()).isEqualTo("1.2.25");

        String legacyUrl = url("legacy_compare");
        Flyway.configure().dataSource(legacyUrl, "sa", "").locations("classpath:db/migration")
                .target("1.2.55").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        try (Connection finalDb = DriverManager.getConnection(finalUrl, "sa", "");
             Connection legacyDb = DriverManager.getConnection(legacyUrl, "sa", "")) {
            assertThat(columns(finalDb, "host_security_notification"))
                    .containsExactlyElementsOf(columns(legacyDb, "host_security_notification"));
            assertThat(uniqueKeyColumns(finalDb, "host_security_notification").values())
                    .containsExactlyInAnyOrderElementsOf(
                            uniqueKeyColumns(legacyDb, "host_security_notification").values());
        }
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:h3b_" + suffix + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static List<String> columns(Connection connection, String table) throws Exception {
        List<String> columns = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet rows = meta.getColumns(null, null, table.toUpperCase(Locale.ROOT), null)) {
            while (rows.next()) columns.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
        }
        if (columns.isEmpty()) {
            try (ResultSet rows = meta.getColumns(null, null, table, null)) {
                while (rows.next()) columns.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return columns.stream().sorted().toList();
    }

    private static Map<String, List<String>> uniqueKeyColumns(Connection connection, String table) throws Exception {
        Map<String, List<String>> result = new LinkedHashMap<>();
        DatabaseMetaData meta = connection.getMetaData();
        String name = table;
        try (ResultSet rows = meta.getTables(null, null, null, new String[]{"TABLE"})) {
            while (rows.next()) {
                if (table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) {
                    name = rows.getString("TABLE_NAME");
                    break;
                }
            }
        }
        try (ResultSet rows = meta.getIndexInfo(null, null, name, true, false)) {
            while (rows.next()) {
                String index = rows.getString("INDEX_NAME");
                String column = rows.getString("COLUMN_NAME");
                if (index == null || column == null) continue;
                result.computeIfAbsent(index.toUpperCase(Locale.ROOT), ignored -> new ArrayList<>())
                        .add(column.toUpperCase(Locale.ROOT));
            }
        }
        return result;
    }
}
