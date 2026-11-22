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

/** Proves both chains add the H-2 script tables without changing the H-1 checksum-frozen chain. */
@DisplayName("H-2 script version and attempt migration — legacy and final chains")
class HostSecurityScriptMigrationH2Test {

    private static final List<String> TABLES = List.of(
            "host_security_script_version", "host_security_script_attempt");

    @Test
    @DisplayName("legacy V1_2_53 upgrades from 1.2.52 and is idempotent")
    void legacyChainAddsScriptTables() throws Exception {
        String url = url("legacy");
        var before = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration").target("1.2.52")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isPositive();
        assertThat(before.info().current().getVersion().getVersion()).isEqualTo("1.2.52");
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columns(connection, "host_security_script_version")).isEmpty();
        }

        var after = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration").target("1.2.53")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.53");
        assertThat(after.migrate().migrationsExecuted).isZero();
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertScriptSchema(connection);
        }
    }

    @Test
    @DisplayName("final V1_2_23 installs exactly the same script schema")
    void finalChainMatchesLegacySchema() throws Exception {
        String finalUrl = url("final");
        var finalFlyway = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.23")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(finalFlyway.migrate().migrationsExecuted).isEqualTo(25);
        assertThat(finalFlyway.info().current().getVersion().getVersion()).isEqualTo("1.2.23");

        String legacyUrl = url("legacy_compare");
        Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").target("1.2.53")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        try (Connection finalDb = DriverManager.getConnection(finalUrl, "sa", "");
             Connection legacyDb = DriverManager.getConnection(legacyUrl, "sa", "")) {
            assertScriptSchema(finalDb);
            for (String table : TABLES) {
                assertThat(columns(finalDb, table)).as("final %s columns", table)
                        .containsExactlyElementsOf(columns(legacyDb, table));
                assertThat(uniqueKeyColumns(finalDb, table).values()).as("final %s unique key columns", table)
                        .containsExactlyInAnyOrderElementsOf(uniqueKeyColumns(legacyDb, table).values());
            }
        }
    }

    private static void assertScriptSchema(Connection connection) throws Exception {
        assertThat(columns(connection, "host_security_script_version")).containsExactlyElementsOf(List.of(
                "active", "content", "coverage", "created_at", "created_by", "finding_id", "id",
                "impact", "kind", "preconditions", "purpose", "result_contract_json", "sha256", "version"));
        assertThat(columns(connection, "host_security_script_attempt")).containsExactlyElementsOf(List.of(
                "agent_id", "applied_at", "apply_state", "confirmation_id", "created_at",
                "execution_state", "finding_id", "finding_revision", "generation", "id",
                "idempotency_key", "job_id", "received_at", "result_code", "result_summary",
                "script_sha256", "script_version_id", "task_id"));
        assertThat(uniqueKeyColumns(connection, "host_security_script_version"))
                .containsValue(List.of("FINDING_ID", "KIND", "VERSION"));
        assertThat(uniqueKeyColumns(connection, "host_security_script_attempt"))
                .containsValue(List.of("FINDING_ID", "IDEMPOTENCY_KEY"));
        assertThat(primaryKey(connection, "host_security_script_version")).containsExactly("ID");
        assertThat(primaryKey(connection, "host_security_script_attempt")).containsExactly("ID");
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:host_security_scripts_" + suffix + "_" + UUID.randomUUID()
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
