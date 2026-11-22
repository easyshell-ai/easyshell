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

/** Proves both migration chains install the same five H-1 tables on H2(MODE=MySQL). */
@DisplayName("H-1 host security migration — legacy and final chains")
class HostSecurityMigrationH2Test {

    private static final List<String> TABLES = List.of(
            "host_security_scan", "host_security_scan_target", "host_security_finding",
            "host_security_observation", "host_security_state_event");

    @Test
    @DisplayName("legacy V1_2_51 upgrades from 1.2.50 and is idempotent")
    void legacyChainAddsSecurityTables() throws Exception {
        String url = url("legacy");
        var before = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.50").baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(before.migrate().migrationsExecuted).isPositive();
        assertThat(before.info().current().getVersion().getVersion()).isEqualTo("1.2.50");

        var after = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1.2.51")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(after.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(after.info().current().getVersion().getVersion()).isEqualTo("1.2.51");
        assertThat(after.migrate().migrationsExecuted).isZero();

        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            assertSecuritySchema(connection);
        }
    }

    @Test
    @DisplayName("final V1_2_21 installs the same schema as the legacy SQL migration")
    void finalChainMatchesLegacySchema() throws Exception {
        String finalUrl = url("final");
        var finalFlyway = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration")
                .target("1.2.21")
                .baselineVersion("1.1.2").baselineOnMigrate(true)
                .cleanDisabled(true).validateOnMigrate(true).load();
        assertThat(finalFlyway.migrate().migrationsExecuted).isEqualTo(23);
        assertThat(finalFlyway.info().current().getVersion().getVersion()).isEqualTo("1.2.21");

        String legacyUrl = url("legacy_compare");
        Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").target("1.2.51")
                .baselineOnMigrate(true).baselineVersion("0")
                .cleanDisabled(true).validateOnMigrate(true).load().migrate();

        try (Connection finalDb = DriverManager.getConnection(finalUrl, "sa", "");
             Connection legacyDb = DriverManager.getConnection(legacyUrl, "sa", "")) {
            assertSecuritySchema(finalDb);
            for (String table : TABLES) {
                assertThat(columns(finalDb, table)).as("final %s columns", table)
                        .containsExactlyElementsOf(columns(legacyDb, table));
                assertThat(uniqueKeyColumns(finalDb, table).values()).as("final %s unique key columns", table)
                        .containsExactlyInAnyOrderElementsOf(uniqueKeyColumns(legacyDb, table).values());
            }
        }
    }

    private static void assertSecuritySchema(Connection connection) throws Exception {
        for (String table : TABLES) {
            assertThat(columns(connection, table)).as("table %s exists", table).isNotEmpty();
        }
        assertThat(columns(connection, "host_security_finding")).containsExactlyElementsOf(List.of(
                "accepted_until", "agent_id", "asset_key", "attack_scenario", "confidence", "created_at",
                "created_by", "description", "disposition", "fingerprint", "first_seen_at", "generation",
                "id", "last_seen_at", "location", "references_json", "remediation_json", "resolved_at",
                "severity", "title", "type", "updated_at", "verification_json", "version"));
        assertThat(columns(connection, "host_security_observation")).containsExactlyElementsOf(List.of(
                "created_at", "evidence_summary", "finding_id", "finding_revision", "id", "job_id", "late",
                "observed_at", "received_at", "result_code", "scan_id", "session_id", "source", "task_id",
                "tool_call_id"));
        assertThat(columns(connection, "host_security_state_event")).containsExactlyElementsOf(List.of(
                "actor_user_id", "created_at", "expected_version", "finding_id", "from_disposition",
                "id", "reason", "source", "to_disposition"));

        var scanUnique = uniqueKeyColumns(connection, "host_security_scan");
        assertThat(scanUnique).containsValue(List.of("ACTOR_USER_ID", "SUBMISSION_KEY_DIGEST"));
        assertThat(scanUnique).containsValue(List.of("ACTIVE_SESSION_ID"));
        assertThat(uniqueKeyColumns(connection, "host_security_finding"))
                .containsValue(List.of("AGENT_ID", "GENERATION", "FINGERPRINT"));
        assertThat(uniqueKeyColumns(connection, "host_security_scan_target"))
                .containsValue(List.of("SCAN_ID", "AGENT_ID"));
        assertThat(primaryKey(connection, "host_security_scan_target"))
                .containsExactly("SCAN_ID", "AGENT_ID", "GENERATION");
        assertThat(primaryKey(connection, "host_security_observation")).containsExactly("ID");
        assertThat(primaryKey(connection, "host_security_state_event")).containsExactly("ID");
    }

    private static String url(String suffix) {
        return "jdbc:h2:mem:host_security_" + suffix + "_" + UUID.randomUUID()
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
