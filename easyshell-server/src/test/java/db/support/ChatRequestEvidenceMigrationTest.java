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

class ChatRequestEvidenceMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.100, 1.2.101", "migration, 1.2.129, 1.2.130"})
    void upgradesWithoutInventingHistoricalRequests(String track, String prior, String target) throws SQLException {
        var source = new DriverManagerDataSource("jdbc:h2:mem:evidence_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            db.update("""
                    INSERT INTO ai_chat_actual_usage(invocation_id,session_id,started_at,outcome)
                    VALUES('historical','removed',CURRENT_TIMESTAMP,'UNKNOWN')
                    """);
            assertThat(inventory(track, connection)).contains("MISSING_TABLE:ai_chat_request_evidence");
            var upgrade = Flyway.configure().dataSource(source).locations(path).target(target).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(-916207509);
            upgrade.validate();
            upgrade = Flyway.configure().dataSource(source).locations(path).load();
            upgrade.migrate();
            assertThat(db.queryForList("SELECT * FROM ai_chat_request_evidence")).isEmpty();
            assertThat(db.queryForObject("SELECT outcome FROM ai_chat_actual_usage", String.class)).isEqualTo("UNKNOWN");
            assertThat(inventory(track, connection)).isEmpty();
            ChatRequestEvidenceAssertions.verifyGuardReplay(connection);
            assertThat(inventory(track, connection)).isEmpty();
            ChatRequestEvidenceAssertions.verify(db);
            upgrade.validate();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();

            db.execute("DROP TRIGGER trg_chat_request");
            db.execute("ALTER TABLE ai_chat_request_evidence DROP CONSTRAINT fk_chat_request_session");
            db.execute("ALTER TABLE ai_chat_request_evidence DROP CONSTRAINT ck_chat_request_position");
            db.execute("ALTER TABLE ai_chat_request_evidence ALTER COLUMN response_received SET DEFAULT TRUE");
            db.execute("ALTER TABLE ai_chat_request_evidence ALTER COLUMN snapshot_json VARCHAR(255)");
            db.execute("DROP INDEX idx_chat_request_turn");
            db.execute("CREATE INDEX idx_chat_request_turn ON ai_chat_request_evidence(session_id,turn_id,retry_no)");
            assertThat(inventory(track, connection)).contains(
                    "MISSING_TRIGGER:ai_chat_request_evidence.update",
                    "INVALID_FOREIGN_KEY:ai_chat_request_evidence.session_id",
                    "MISSING_CHECK:ai_chat_request_evidence.ck_chat_request_position",
                    "INVALID_COLUMN:ai_chat_request_evidence.response_received",
                    "INVALID_COLUMN:ai_chat_request_evidence.snapshot_json",
                    "MISSING_INDEX:ai_chat_request_evidence.idx_chat_request_turn");
        }
    }

    private static List<String> inventory(String track, Connection c) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(c)
                : FinalSchemaContract.verifyBusinessActions(c);
    }
}
