package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ClusterRuleMigrationH2Test {
    @ParameterizedTest
    @CsvSource({"migration, 1.2.86, 1.2.87", "finalmigration, 1.2.57, 1.2.58"})
    void appendsRuleSchemaWithoutConvertingOldClusters(String location, String previous, String latest)
            throws Exception {
        String url = "jdbc:h2:mem:rules_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(previous).load().migrate();
            assertThat(JdbcSchemaSupport.tableExists(connection, "cluster_rule_current")).isFalse();
            sql.executeUpdate("INSERT INTO cluster(id,name) VALUES(19,'manual')");
            sql.executeUpdate("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(19,'old')");

            var upgraded = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(latest).load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo(latest);
            assertThat(upgraded.info().current().getChecksum()).isEqualTo(ClusterRuleSchema.checksum());
            upgraded.validate();
            assertThat(upgraded.migrate().migrationsExecuted).isZero();
            assertThat(JdbcSchemaSupport.indexExists(connection, "cluster_agent", "idx_cluster_agent_agent_cluster")).isTrue();
            var lookup = new TreeMap<Short, String>();
            try (var keys = connection.getMetaData().getIndexInfo(null, connection.getSchema(), "cluster_rule_batch_target",
                    false, false)) {
                while (keys.next()) {
                    if ("idx_rule_target_identity_run".equalsIgnoreCase(keys.getString("INDEX_NAME"))) {
                        lookup.put(keys.getShort("ORDINAL_POSITION"), keys.getString("COLUMN_NAME"));
                    }
                }
            }
            assertThat(lookup.values()).containsExactly("agent_id", "generation", "run_id");
            try (var row = sql.executeQuery("SELECT agent_id FROM cluster_agent WHERE cluster_id=19")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("old");
            }
            try (var row = sql.executeQuery("SELECT cluster_id FROM cluster_rule_current WHERE cluster_id=19")) {
                assertThat(row.next()).isFalse();
            }
            sql.executeUpdate("""
                    INSERT INTO cluster_rule_version(cluster_id,rule_version,name,rule_json,schedule_json,
                     auto_add_field_values_json,created_by,created_at)
                    VALUES (19,1,'test','{}','{}','{}',1,CURRENT_TIMESTAMP),(19,2,'test','{}','{}','{}',1,CURRENT_TIMESTAMP)
                    """);
            String insert = """
                    INSERT INTO cluster_rule_batch(cluster_id,rule_version,pause_epoch,executor_id,trigger_type,status,
                     queued_at,scheduled_for) VALUES
                    """;
            sql.executeUpdate(insert + "(19,1,1,1,'SCHEDULE','QUEUED',CURRENT_TIMESTAMP,TIMESTAMP '2026-12-10 03:00:00')");
            sql.executeUpdate("""
                    INSERT INTO cluster_rule_batch_target(batch_id,agent_id,generation)
                    SELECT id,'target',1 FROM cluster_rule_batch WHERE cluster_id=19 AND trigger_type='SCHEDULE'
                    """);
            try (var row = sql.executeQuery("SELECT deferred_at FROM cluster_rule_batch_target WHERE agent_id='target'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getTimestamp(1)).isNull();
            }
            sql.executeUpdate("""
                    UPDATE cluster_rule_batch_target SET deferred_at=TIMESTAMP '2026-12-10 03:00:00.123456'
                    WHERE agent_id='target'
                    """);
            try (var row = sql.executeQuery("SELECT deferred_at FROM cluster_rule_batch_target WHERE agent_id='target'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getObject(1, LocalDateTime.class)).isEqualTo(LocalDateTime.parse("2026-12-10T03:00:00.123456"));
            }
            assertThrows(SQLException.class, () -> sql.executeUpdate(insert
                    + "(19,2,2,1,'SCHEDULE','QUEUED',CURRENT_TIMESTAMP,TIMESTAMP '2026-12-10 03:00:00')"));
            sql.executeUpdate(insert + "(19,1,1,1,'MANUAL','QUEUED',CURRENT_TIMESTAMP,NULL),"
                    + "(19,2,1,1,'MANUAL','QUEUED',CURRENT_TIMESTAMP,NULL)");
            assertThrows(SQLException.class, () -> sql.executeUpdate(insert
                    + "(19,2,1,1,'SCHEDULE','QUEUED',CURRENT_TIMESTAMP,NULL)"));
        }
    }
}
