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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Proves both chains install the H-4 report table with the one-version-per-scan key. */
@DisplayName("H-4 report migration — legacy and final chains")
class HostSecurityReportMigrationH2Test {

    private static final List<String> REPORT_COLUMNS = List.of(
            "created_at", "file_key", "generated_at", "id", "last_error", "mime", "pdf_sha256",
            "renderer_version", "report_version", "scan_id", "size_bytes", "snapshot_json",
            "snapshot_sha256", "status");

    @Test
    @DisplayName("legacy V1_2_56 adds the report table and enforces version/status/FK constraints")
    void legacyChainAddsReportTable() throws Exception {
        String url = url("legacy");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .target("1.2.55").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        var after = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .target("1.2.56").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.56");
        assertThat(after.migrate().migrationsExecuted).isZero();
        after.validate();

        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertThat(columns(connection, "host_security_report"))
                    .containsExactlyElementsOf(REPORT_COLUMNS);
            assertThat(uniqueKeyColumns(connection, "host_security_report"))
                    .containsValue(List.of("SCAN_ID", "REPORT_VERSION"));
            assertThat(importedTables(connection, "host_security_report"))
                    .contains("HOST_SECURITY_SCAN");

            connection.createStatement().execute("INSERT INTO host_security_scan"
                    + "(scan_type,actor_user_id,ai_session_id,submission_key_digest,request_digest,"
                    + "status,coverage,request_snapshot_json) VALUES("
                    + "'MANUAL',7,'session-1','" + "a".repeat(64) + "','" + "b".repeat(64)
                    + "','COMPLETED','COMPLETE','{}')");
            long scanId;
            try (ResultSet rows = connection.createStatement().executeQuery(
                    "SELECT id FROM host_security_scan")) {
                assertThat(rows.next()).isTrue();
                scanId = rows.getLong(1);
            }
            String insert = "INSERT INTO host_security_report"
                    + "(scan_id,report_version,snapshot_json,snapshot_sha256,status,renderer_version)"
                    + " VALUES(" + scanId + ",1,'{}','" + "c".repeat(64) + "','PENDING','h4-test')";
            connection.createStatement().execute(insert);
            assertThatThrownBy(() -> connection.createStatement().execute(insert))
                    .isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> connection.createStatement().execute(
                    "INSERT INTO host_security_report"
                            + "(scan_id,report_version,snapshot_json,snapshot_sha256,status,renderer_version)"
                            + " VALUES(" + scanId + ",0,'{}','" + "d".repeat(64) + "','PENDING','h4-test')"))
                    .isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> connection.createStatement().execute(
                    "INSERT INTO host_security_report"
                            + "(scan_id,report_version,snapshot_json,snapshot_sha256,status,renderer_version)"
                            + " VALUES(999999,2,'{}','" + "e".repeat(64) + "','PENDING','h4-test')"))
                    .isInstanceOf(java.sql.SQLException.class);
            assertThatThrownBy(() -> connection.createStatement().executeUpdate(
                    "UPDATE host_security_report SET status='BOGUS' WHERE report_version=1"))
                    .isInstanceOf(java.sql.SQLException.class);
        }
    }

    @Test
    @DisplayName("final V1_2_26 installs exactly the same report schema as legacy")
    void finalChainMatchesLegacySchema() throws Exception {
        String finalUrl = url("final");
        var before = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.25")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isEqualTo(27);

        var finalFlyway = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").target("1.2.26")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(finalFlyway.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(finalFlyway.info().current().getVersion().getVersion()).isEqualTo("1.2.26");
        assertThat(finalFlyway.migrate().migrationsExecuted).isZero();

        String legacyUrl = url("legacy_compare");
        Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").target("1.2.56")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        try (Connection finalDb = DriverManager.getConnection(finalUrl, "sa", "");
             Connection legacyDb = DriverManager.getConnection(legacyUrl, "sa", "")) {
            assertThat(columns(finalDb, "host_security_report"))
                    .containsExactlyElementsOf(REPORT_COLUMNS);
            assertThat(columns(finalDb, "host_security_report"))
                    .containsExactlyElementsOf(columns(legacyDb, "host_security_report"));
            assertThat(uniqueKeyColumns(finalDb, "host_security_report").values())
                    .containsExactlyInAnyOrderElementsOf(
                            uniqueKeyColumns(legacyDb, "host_security_report").values());
        }
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:h4_report_" + suffix + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static List<String> columns(Connection connection, String table) throws Exception {
        var result = new TreeSet<String>();
        DatabaseMetaData meta = connection.getMetaData();
        for (String name : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rows = meta.getColumns(null, null, name, null)) {
                while (rows.next()) result.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
            if (!result.isEmpty()) break;
        }
        return new ArrayList<>(result);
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

    private static List<String> importedTables(Connection connection, String table) throws Exception {
        List<String> result = new ArrayList<>();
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
        try (ResultSet rows = meta.getImportedKeys(null, null, name)) {
            while (rows.next()) result.add(rows.getString("PKTABLE_NAME").toUpperCase(Locale.ROOT));
        }
        return result;
    }
}
