package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class InspectionVerdictMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.97", "migration, 1.2.126"})
    void preservesHistoricalReportsWithoutInventingVerdictsReceiptsOrDeadlines(String track, String prior)
            throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inspection_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            SendEvidenceAssertions.seedHistoricalResult(db);
            db.update("""
                    INSERT INTO ai_inspect_report(id,status,postprocess_state,ai_analysis,script_output)
                    VALUES(41,'success','completed','historical analysis','original output'),
                          (42,'success','pending',NULL,'pending output')
                    """);
            String history = "SELECT id,status,postprocess_state,ai_analysis,script_output FROM ai_inspect_report ORDER BY id";
            var before = db.queryForList(history);
            assertThat(inventory(track, connection)).contains("MISSING_COLUMN:ai_inspect_report.inspection_verdict",
                    "MISSING_COLUMN:job_send_attempt.result_coverage",
                    "MISSING_COLUMN:ai_inspect_report.notification_receipts", "MISSING_COLUMN:ai_inspect_report.analysis_deadline",
                    "MISSING_INDEX:ai_inspect_report.idx_air_analysis_deadline");

            var upgrade = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(4);
            upgrade.validate();
            assertThat(inventory(track, connection)).isEmpty();
            assertThat(db.queryForList(history)).isEqualTo(before);
            assertThat(db.queryForList("""
                    SELECT id FROM ai_inspect_report WHERE inspection_verdict IS NULL AND notification_receipts IS NULL
                        AND analysis_deadline IS NULL AND output_coverage IS NULL ORDER BY id
                    """, Long.class)).containsExactly(41L, 42L);
            db.update("""
                    UPDATE ai_inspect_report SET inspection_verdict='{}',notification_receipts='[]',
                        analysis_deadline='2026-12-18 14:30:00.123456' WHERE id=42
                    """);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            SendEvidenceAssertions.verify(db);
            assertThat(db.queryForList("""
                    SELECT id FROM ai_inspect_report WHERE postprocess_state='pending' AND inspection_verdict='{}'
                        AND notification_receipts='[]' AND analysis_deadline='2026-12-18 14:30:00.123456'
                    """, Long.class)).containsExactly(42L);

            db.execute("DROP INDEX idx_air_analysis_deadline");
            db.execute("DROP TRIGGER trg_send_evidence");
            db.execute("ALTER TABLE job_send_attempt ALTER COLUMN result_coverage VARCHAR(32)");
            db.execute("ALTER TABLE ai_inspect_report ALTER COLUMN inspection_verdict VARCHAR(128)");
            db.execute("ALTER TABLE ai_inspect_report ALTER COLUMN notification_receipts VARCHAR(4096)");
            db.execute("ALTER TABLE ai_inspect_report ALTER COLUMN analysis_deadline DATETIME(3)");
            db.execute("CREATE INDEX idx_air_analysis_deadline ON ai_inspect_report(postprocess_state,id,analysis_deadline)");
            assertThat(inventory(track, connection)).contains("INVALID_COLUMN:ai_inspect_report.inspection_verdict",
                    "INVALID_COLUMN:job_send_attempt.result_coverage", "MISSING_TRIGGER:job_send_attempt.trg_send_evidence:update",
                    "INVALID_COLUMN:ai_inspect_report.notification_receipts", "INVALID_COLUMN:ai_inspect_report.analysis_deadline",
                    "MISSING_INDEX:ai_inspect_report.idx_air_analysis_deadline");
        }
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
    }
}
