package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpsInquiryRequestMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.97", "migration, 1.2.126"})
    void preservesInquiryHistoryAndReservesOnlyRunningBindings(String track, String prior) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:inquiry_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String path = "classpath:db/" + track;
        try (var connection = source.getConnection()) {
            var db = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            Flyway.configure().dataSource(source).locations(path).target(prior).load().migrate();
            db.update("""
                    INSERT INTO ai_ops_inquiry(id,session_id,user_id,question,answer,created_at)
                    VALUES(41,'original',42,'question','answer','2026-12-17 01:02:03.123456')
                    """);
            var history = db.queryForList("SELECT * FROM ai_ops_inquiry");
            assertThat(inventory(track, connection)).contains("MISSING_TABLE:ai_ops_inquiry_request");

            var upgrade = Flyway.configure().dataSource(source).locations(path).load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(4);
            upgrade.validate();
            assertThat(inventory(track, connection)).isEmpty();
            assertThat(db.queryForList("SELECT * FROM ai_ops_inquiry_request")).isEmpty();
            verifyAdmission(db);
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(db.queryForList("SELECT * FROM ai_ops_inquiry")).isEqualTo(history);
            assertThat(db.queryForList("""
                    SELECT run_id FROM ai_ops_inquiry_request WHERE active_binding IS NULL
                        AND deadline='2026-12-18 01:02:03.123456' ORDER BY run_id
                    """, String.class)).containsExactly("first", "second", "third");

            db.execute("ALTER TABLE ai_ops_inquiry_request DROP CONSTRAINT ck_ops_inquiry_request_state");
            db.execute("ALTER TABLE ai_ops_inquiry_request DROP CONSTRAINT uk_ops_inquiry_request_active");
            db.execute("ALTER TABLE ai_ops_inquiry_request DROP CONSTRAINT uk_ops_inquiry_request_run");
            db.execute("ALTER TABLE ai_ops_inquiry_request DROP CONSTRAINT uk_ops_inquiry_request_reply");
            db.execute("ALTER TABLE ai_ops_inquiry_request DROP PRIMARY KEY");
            db.execute("ALTER TABLE ai_ops_inquiry_request ALTER COLUMN binding_digest VARCHAR(64)");
            db.execute("ALTER TABLE ai_ops_inquiry_request ALTER COLUMN run_id DROP NOT NULL");
            db.execute("ALTER TABLE ai_ops_inquiry_request ALTER COLUMN state SET DEFAULT 'RUNNING'");
            db.execute("ALTER TABLE ai_ops_inquiry_request ALTER COLUMN deadline DATETIME(3)");
            assertThat(inventory(track, connection)).contains(
                    "MISSING_CHECK:ai_ops_inquiry_request.ck_ops_inquiry_request_state",
                    "MISSING_PRIMARY_KEY:ai_ops_inquiry_request.actor_id,key_digest",
                    "MISSING_UNIQUE_SLOT:ai_ops_inquiry_request.active_binding",
                    "MISSING_UNIQUE_SLOT:ai_ops_inquiry_request.run_id",
                    "MISSING_UNIQUE_SLOT:ai_ops_inquiry_request.reply_id",
                    "INVALID_COLUMN:ai_ops_inquiry_request.binding_digest", "INVALID_COLUMN:ai_ops_inquiry_request.run_id",
                    "INVALID_COLUMN:ai_ops_inquiry_request.state", "INVALID_COLUMN:ai_ops_inquiry_request.deadline");
        }
    }

    private static void verifyAdmission(JdbcTemplate db) {
        String insert = """
                INSERT INTO ai_ops_inquiry_request(actor_id,key_digest,binding_digest,request_digest,run_id,
                    active_binding,state,deadline) VALUES(?,?,?,?,?,?,'RUNNING','2026-12-18 01:02:03.123456')
                """;
        String update = "UPDATE ai_ops_inquiry_request SET state=?,active_binding=?,reply_id=? WHERE run_id=?";
        String key = "a".repeat(64);
        String binding = "b".repeat(64);
        String other = "c".repeat(64);
        String request = "d".repeat(64);
        assertThat(db.update(insert, 42, key, binding, request, "first", binding)).isOne();
        assertThatThrownBy(() -> db.update(insert, 42, key, other, request, "second", other))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> db.update(insert, 43, key, binding, request, "second", binding))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> db.update(insert, 43, key, other, request, "first", other))
                .isInstanceOf(DuplicateKeyException.class);

        for (String invalid : List.of("RUNNING", "COMPLETED", "PENDING")) {
            assertThatThrownBy(() -> db.update(update, invalid, null, null, "first"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> db.update(update, "RUNNING", other, null, "first"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update(update, "RUNNING", binding, 101, "first"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update(update, "COMPLETED", binding, 101, "first"))
                .isInstanceOf(DataIntegrityViolationException.class);
        for (String terminal : List.of("FAILED", "UNKNOWN")) {
            assertThatThrownBy(() -> db.update(update, terminal, binding, null, "first"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> db.update(update, terminal, null, 101, "first"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        assertThat(db.update(update, "COMPLETED", null, 101, "first")).isOne();
        assertThat(db.update(insert, 43, key, binding, request, "second", binding)).isOne();
        assertThatThrownBy(() -> db.update(update, "COMPLETED", null, 101, "second"))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(db.update(update, "FAILED", null, null, "second")).isOne();
        assertThat(db.update(insert, 42, other, binding, request, "third", binding)).isOne();
        assertThat(db.update(update, "UNKNOWN", null, null, "third")).isOne();
    }

    private static List<String> inventory(String track, Connection connection) throws SQLException {
        return "finalmigration".equals(track) ? FinalSchemaContract.verifyCurrent(connection)
                : FinalSchemaContract.verifyBusinessActions(connection);
    }
}
