package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Both Flyway chains must produce the agent lifecycle tables and credential linkage. */
class AgentLifecycleMigrationTest {

    @Test
    void legacyChainCreatesLifecycleTablesAndCredentialColumn() throws Exception {
        String url = url();
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration").load().migrate();
        assertSchema(url);
    }

    @Test
    void finalChainCreatesTheSameLifecycleSchema() throws Exception {
        String url = url();
        var flyway = Flyway.configure().dataSource(url, "sa", "")
                .locations("classpath:db/finalmigration")
                .baselineVersion("1.1.2").baselineOnMigrate(true).load();
        flyway.migrate();
        assertSchema(url);
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            var failures = FinalSchemaContract.verify(connection);
            assertTrue(failures.stream().noneMatch(failure -> failure.contains("agent_bootstrap_session")
                            || failure.contains("agent_config_override")),
                    () -> "agent lifecycle schema contract failures: " + failures);
        }
    }

    private static void assertSchema(String url) throws Exception {
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=SCHEMA() AND table_name='agent_bootstrap_session'"));
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=SCHEMA() AND table_name='agent_config_override'"));
            assertEquals(1, count(statement, "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='host_credential' AND column_name='bootstrap_session_id'"));
            assertEquals(20, count(statement, "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='agent_bootstrap_session'"));
            assertEquals(4, count(statement, "SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='agent_config_override'"));
        }
    }

    private static int count(Statement statement, String sql) throws Exception {
        try (ResultSet rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static String url() {
        return "jdbc:h2:mem:lifecycle_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }
}
