package com.easyshell.server.hostsecurity;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Host security usability migration — legacy V1_2_58 and final V1_2_28")
class HostSecurityUsabilityMigrationH2Test {

    private static String url() {
        return "jdbc:h2:mem:hs_usability_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static List<String> columns(Connection connection, String table) throws SQLException {
        List<String> cols = new ArrayList<>();
        try (ResultSet rs = connection.getMetaData().getColumns(null, null, table, null)) {
            while (rs.next()) cols.add(rs.getString("COLUMN_NAME").toLowerCase());
        }
        return cols;
    }

    @Test
    @DisplayName("legacy V1_2_58 and final V1_2_28 install identical ai_run_id and severity_rationale columns")
    void dualChainAddsUsabilityColumnsAndRepeatsAsNoop() throws Exception {
        String legacyUrl = url();
        String finalUrl = url();

        Flyway legacy = Flyway.configure().dataSource(legacyUrl, "sa", "")
                .locations("classpath:db/migration").load();
        assertThat(legacy.migrate().migrationsExecuted).isPositive();
        assertThat(legacy.migrate().migrationsExecuted).isZero();
        assertThat(legacy.info().pending()).as("legacy migration chain must be fully applied").isEmpty();
        assertThat(legacy.info().current()).isNotNull();

        Flyway finalChain = Flyway.configure().dataSource(finalUrl, "sa", "")
                .locations("classpath:db/finalmigration").load();
        assertThat(finalChain.migrate().migrationsExecuted).isPositive();
        assertThat(finalChain.migrate().migrationsExecuted).isZero();
        assertThat(finalChain.info().pending()).as("final migration chain must be fully applied").isEmpty();
        assertThat(finalChain.info().current()).isNotNull();

        try (Connection lConn = DriverManager.getConnection(legacyUrl, "sa", "");
             Connection fConn = DriverManager.getConnection(finalUrl, "sa", "")) {
            List<String> legacyScanCols = columns(lConn, "host_security_scan");
            List<String> finalScanCols = columns(fConn, "host_security_scan");
            assertThat(legacyScanCols).contains("ai_run_id");
            assertThat(finalScanCols).containsExactlyInAnyOrderElementsOf(legacyScanCols);

            List<String> legacyFindingCols = columns(lConn, "host_security_finding");
            List<String> finalFindingCols = columns(fConn, "host_security_finding");
            assertThat(legacyFindingCols).contains("severity_rationale");
            assertThat(finalFindingCols).containsExactlyInAnyOrderElementsOf(legacyFindingCols);
        }
    }
}
