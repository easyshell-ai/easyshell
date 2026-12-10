package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowRunAdmissionMigrationTest {
    @TempDir Path databaseDirectory;

    @ParameterizedTest
    @CsvSource({
            "db/finalmigration, 1.2.68, 1.2.69",
            "db/migration, 1.2.97, 1.2.98"
    })
    void upgradeSeedsOneAdmissionRowAndPreservesQueuedRuns(String location, String previous, String next)
            throws SQLException {
        String url = "jdbc:h2:file:" + databaseDirectory.resolve("workflow-admission")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_ON_EXIT=FALSE";
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:" + location)
                .target(previous).load().migrate();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO workflow_run (id, workflow_id, version_id, version_no, trigger_type, status)
                    VALUES ('existing', 1, 1, 1, 'manual', 'queued')
                    """);
        }

        Flyway upgraded = Flyway.configure().dataSource(url, "sa", "").locations("classpath:" + location)
                .target(next).load();
        assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
        upgraded.validate();
        assertThat(upgraded.migrate().migrationsExecuted).isZero();
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT id FROM workflow_run_admission")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(1);
                assertThat(rows.next()).isFalse();
            }
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO workflow_run_admission (id) VALUES (2)"))
                    .isInstanceOf(SQLException.class);
            try (var rows = statement.executeQuery("SELECT status FROM workflow_run WHERE id = 'existing'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("queued");
            }
        }
    }
}
