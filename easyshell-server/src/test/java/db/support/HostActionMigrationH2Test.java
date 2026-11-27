package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Both Flyway chains must expose the same durable host_action ledger. */
class HostActionMigrationH2Test {

    @Test
    void legacyChainCreatesTheHostActionLedger() throws Exception {
        String url = url("legacy");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration").load().migrate();

        assertLedger(url);
        var repeat = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .load().migrate();
        assertThat(repeat.migrationsExecuted).isZero();
    }

    @Test
    void finalChainCreatesTheSameHostActionLedger() throws Exception {
        String url = url("final");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/finalmigration")
                .load().migrate();

        assertLedger(url);
    }

    @Test
    void sharedInstallerIsIdempotentForAlreadyMigratedDatabases() throws Exception {
        try (var connection = DriverManager.getConnection(url("helper"), "sa", "")) {
            HostActionSchema.install(connection);
            HostActionSchema.install(connection);
            assertThat(HostActionSchema.checksum()).isNotZero();
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                         + "WHERE table_schema=SCHEMA() AND table_name='host_action'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(11);
            }
        }
    }

    private void assertLedger(String url) throws Exception {
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='host_action' AND column_name IN "
                    + "('id','agent_id','generation','action','status','requested_by','reason',"
                    + "'created_at','sent_at','completed_at','error')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(11);
            }
            statement.execute("INSERT INTO host_action(id,agent_id,generation,action,status,requested_by,"
                    + "reason,created_at,sent_at,completed_at,error) VALUES "
                    + "('123e4567-e89b-12d3-a456-426614174000','host',3,'REBOOT_HOST','SENT',7,NULL,"
                    + "CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6),NULL,NULL)");
            try (ResultSet rows = statement.executeQuery("SELECT status FROM host_action")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("SENT");
            }
        }
    }

    private static String url(String name) {
        return "jdbc:h2:mem:host_action_" + name + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }
}
