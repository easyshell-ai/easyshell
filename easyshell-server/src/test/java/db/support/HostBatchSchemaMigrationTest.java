package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostBatchSchemaMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration,1.2.61,1.2.62", "migration,1.2.90,1.2.91"})
    void upgradeRetainsAssetsAndEnforcesReceiptIdentity(String chain, String previous, String version) throws Exception {
        String url = "jdbc:h2:mem:batch_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + chain)
                .target(previous).load().migrate();
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            sql.executeUpdate("INSERT INTO agent(id,hostname,ip,status,runtime_json) VALUES('retained','kept','192.0.2.10',0,'{}')");
            sql.executeUpdate("INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status) "
                    + "VALUES(973,'192.0.2.11',22,'fixture','password','SAVED')");
            Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + chain)
                    .target(version).load().migrate();
            try (var rows = sql.executeQuery("SELECT hostname,runtime_json,runtime_generation FROM agent WHERE id='retained'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("kept");
                assertThat(rows.getString(2)).isEqualTo("{}");
                assertThat(rows.getObject(3)).isNull();
            }
            try (var rows = sql.executeQuery("SELECT provision_status FROM host_credential WHERE id=973")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("SAVED");
            }
            sql.executeUpdate("""
                    INSERT INTO host_batch_operation(id,actor_id,session_generation,session_token_id,
                        action,values_json,created_at,expires_at)
                    VALUES('batch',501,0,'session','REMOVE_RECORD','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
            String target = """
                    INSERT INTO host_batch_target(batch_id,position,target_key,agent_id,label,applicability,fingerprint,status)
                    VALUES('%s',%d,'agent:retained','retained','kept','EXECUTABLE','fingerprint','PREVIEW')
                    """;
            assertThat(sql.executeUpdate(target.formatted("batch", 0))).isEqualTo(1);
            assertThatThrownBy(() -> sql.executeUpdate(target.formatted("batch", 1))).isInstanceOf(SQLException.class);
            assertThatThrownBy(() -> sql.executeUpdate(target.formatted("missing", 2))).isInstanceOf(SQLException.class);
            sql.executeUpdate("DELETE FROM agent WHERE id='retained'");
            try (var rows = sql.executeQuery("SELECT label FROM host_batch_target WHERE batch_id='batch'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("kept");
            }
        }
    }
}
