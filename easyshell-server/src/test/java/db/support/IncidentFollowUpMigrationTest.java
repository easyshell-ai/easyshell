package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class IncidentFollowUpMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration,1.2.103", "migration,1.2.132"})
    void restartKeepsTheClaimAndRejectsABrokenDueColumn(String chain, String prior) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            String path = "classpath:db/" + chain;
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            var upgrade = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            db.update("""
                    INSERT INTO ai_ops_follow_up(incident_id,attempt_id,sample_run_id,sample_json,state)
                    VALUES(26,17,2060,'{}','PENDING')
                    """);
            assertThat(Flyway.configure().dataSource(source).locations(path).load().migrate().migrationsExecuted).isZero();
            assertThat(db.queryForObject("""
                    SELECT incident_id FROM ai_ops_follow_up WHERE state='PENDING' AND due_at<=CURRENT_TIMESTAMP(6)
                    """, Long.class)).isEqualTo(26);
            assertThat(FinalSchemaContract.verifyBusinessActions(connection)).isEmpty();
            db.execute("ALTER TABLE ai_ops_follow_up ALTER COLUMN due_at DROP DEFAULT");
            assertThat(FinalSchemaContract.verifyBusinessActions(connection))
                    .contains("INVALID_COLUMN:ai_ops_follow_up.due_at");
        }
    }
}
