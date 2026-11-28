package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Both Flyway chains must expose the same cluster custom field schema. */
class ClusterCustomFieldMigrationH2Test {

    @Test
    void legacyChainCreatesTheCustomFieldTables() throws Exception {
        String url = url("legacy");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration").load().migrate();

        assertSchema(url);
        var repeat = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
                .load().migrate();
        assertThat(repeat.migrationsExecuted).isZero();
    }

    @Test
    void finalChainCreatesTheSameCustomFieldTables() throws Exception {
        String url = url("final");
        Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/finalmigration")
                .load().migrate();

        assertSchema(url);
    }

    @Test
    void sharedInstallerIsIdempotent() throws Exception {
        try (var connection = DriverManager.getConnection(url("helper"), "sa", "")) {
            ClusterCustomFieldSchema.install(connection);
            ClusterCustomFieldSchema.install(connection);
            assertThat(ClusterCustomFieldSchema.checksum()).isNotZero();
        }
    }

    private void assertSchema(String url) throws Exception {
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='cluster_custom_field' AND column_name IN "
                    + "('id','cluster_id','label','field_type','options_json','required','sort_order','created_at')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(8);
            }
            try (ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=SCHEMA() AND table_name='cluster_agent_field' AND column_name IN "
                    + "('cluster_id','agent_id','field_id','value_json','updated_at')")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(5);
            }
            statement.execute("INSERT INTO cluster(id,name,membership_revision) VALUES(1,'cluster',1)");
            statement.execute("INSERT INTO cluster_custom_field(id,cluster_id,label,field_type,options_json,"
                    + "required,sort_order,created_at) VALUES(10,1,'environment','single_select','[\"prod\",\"test\"]',"
                    + "TRUE,0,CURRENT_TIMESTAMP(6))");
            statement.execute("INSERT INTO cluster_agent_field(cluster_id,agent_id,field_id,value_json,updated_at) "
                    + "VALUES(1,'host',10,'\"prod\"',CURRENT_TIMESTAMP(6))");
            try (ResultSet rows = statement.executeQuery("SELECT value_json FROM cluster_agent_field")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("\"prod\"");
            }
        }
    }

    private static String url(String name) {
        return "jdbc:h2:mem:cluster_fields_" + name + "_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }
}
