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
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Proves both chains install the H-3 schedule columns without rewriting old SCRIPT rows. */
@DisplayName("H-3 scheduled security migration — legacy and final chains")
class HostSecurityScheduleMigrationH2Test {

    private static final List<String> TABLES = List.of(
            "ai_scheduled_task", "ai_schedule_occurrence", "host_security_scan");

    @Test
    @DisplayName("legacy V1_2_54 upgrades from 1.2.53, defaults old rows to SCRIPT semantics and is idempotent")
    void legacyChainAddsScheduleColumns() throws Exception {
        String url = url("legacy");
        var before = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.53").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isPositive();
        assertThat(before.info().current().getVersion().getVersion()).isEqualTo("1.2.53");
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            connection.createStatement().execute("INSERT INTO ai_scheduled_task"
                    + "(name,task_type,cron_expression,target_type,target_ids,enabled,created_by) "
                    + "VALUES('legacy-inspect','inspect','0 3 * * * *','agent','host-1',TRUE,7)");
            assertThat(columns(connection, "ai_scheduled_task")).doesNotContain("security_policy_json");
        }

        var after = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration").target("1.2.54")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.54");
        assertThat(after.migrate().migrationsExecuted).isZero();

        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertScheduleSchema(connection);
            try (var rows = connection.createStatement().executeQuery(
                    "SELECT task_type,security_policy_json,definition_version FROM ai_scheduled_task "
                            + "WHERE name='legacy-inspect'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("inspect");
                assertThat(rows.getString(2)).isNull();
                assertThat(rows.getInt(3)).isEqualTo(1);
            }
            connection.createStatement().execute("INSERT INTO ai_schedule_occurrence"
                    + "(id,scheduled_task_id,slot_key,state,definition_version) "
                    + "VALUES('occ-skip','1','security:1:1700000000:v1','SKIPPED_OVERLAP',1)");
            try (var rows = connection.createStatement().executeQuery(
                    "SELECT state FROM ai_schedule_occurrence WHERE id='occ-skip'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("SKIPPED_OVERLAP");
            }
        }
    }

    @Test
    @DisplayName("final V1_2_24 installs exactly the same schedule schema")
    void finalChainMatchesLegacySchema() throws Exception {
        String finalUrl = url("final");
        var finalFlyway = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.24")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(finalFlyway.migrate().migrationsExecuted).isEqualTo(26);
        assertThat(finalFlyway.info().current().getVersion().getVersion()).isEqualTo("1.2.24");

        String legacyUrl = url("legacy_compare");
        Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").target("1.2.54")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        try (Connection finalDb = DriverManager.getConnection(finalUrl, "sa", "");
             Connection legacyDb = DriverManager.getConnection(legacyUrl, "sa", "")) {
            assertScheduleSchema(finalDb);
            for (String table : TABLES) {
                assertThat(columns(finalDb, table)).as("final %s columns", table)
                        .containsExactlyElementsOf(columns(legacyDb, table));
                assertThat(uniqueKeyColumns(finalDb, table).values()).as("final %s unique keys", table)
                        .containsExactlyInAnyOrderElementsOf(uniqueKeyColumns(legacyDb, table).values());
            }
        }
    }

    private static void assertScheduleSchema(Connection connection) throws Exception {
        assertThat(columns(connection, "ai_scheduled_task")).contains(
                "security_policy_json", "definition_version");
        assertThat(columns(connection, "ai_schedule_occurrence")).contains(
                "scheduled_for", "definition_version", "definition_snapshot_json",
                "target_snapshot_json", "scan_id", "run_id", "skip_reason");
        assertThat(columns(connection, "host_security_scan")).contains(
                "occurrence_id", "active_schedule_key");
        assertThat(uniqueKeyColumns(connection, "host_security_scan"))
                .containsValue(List.of("ACTIVE_SCHEDULE_KEY"));
        assertThat(uniqueKeyColumns(connection, "ai_schedule_occurrence"))
                .containsValue(List.of("SCHEDULED_TASK_ID", "SLOT_KEY"));
        assertThat(primaryKey(connection, "ai_schedule_occurrence")).containsExactly("ID");
        assertThat(primaryKey(connection, "ai_scheduled_task")).containsExactly("ID");
        assertThat(primaryKey(connection, "host_security_scan")).containsExactly("ID");
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:host_security_schedule_" + suffix + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static List<String> columns(Connection connection, String table) throws Exception {
        var result = new TreeSet<String>();
        DatabaseMetaData meta = connection.getMetaData();
        for (String pattern : List.of(table, table.toUpperCase(Locale.ROOT))) {
            try (ResultSet rows = meta.getColumns(null, null, pattern, null)) {
                while (rows.next()) result.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(result);
    }

    private static Map<String, List<String>> uniqueKeyColumns(Connection connection, String table) throws Exception {
        Map<String, List<String>> result = new LinkedHashMap<>();
        DatabaseMetaData meta = connection.getMetaData();
        for (String pattern : List.of(table, table.toUpperCase(Locale.ROOT))) {
            boolean found = false;
            try (ResultSet rows = meta.getIndexInfo(null, null, pattern, true, false)) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    if (name == null) continue;
                    List<String> columns = result.computeIfAbsent(name.toUpperCase(Locale.ROOT), key -> new ArrayList<>());
                    short ordinal = rows.getShort("ORDINAL_POSITION");
                    while (columns.size() < ordinal) columns.add(null);
                    columns.set(ordinal - 1, rows.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                    found = true;
                }
            }
            if (found) break;
        }
        return result;
    }

    private static List<String> primaryKey(Connection connection, String table) throws Exception {
        for (String pattern : List.of(table.toUpperCase(Locale.ROOT), table)) {
            List<String> columns = new ArrayList<>();
            try (ResultSet rows = connection.getMetaData().getPrimaryKeys(null, null, pattern)) {
                while (rows.next()) {
                    int position = rows.getShort("KEY_SEQ");
                    while (columns.size() < position) columns.add(null);
                    columns.set(position - 1, rows.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (!columns.isEmpty()) return columns;
        }
        return List.of();
    }
}
