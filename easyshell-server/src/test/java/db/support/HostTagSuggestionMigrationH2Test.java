package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HostTagSuggestionMigrationH2Test {
    @ParameterizedTest
    @CsvSource({"migration, 1.2.87, 1.2.88", "finalmigration, 1.2.58, 1.2.59"})
    void addsReceiptsWithoutChangingExistingTags(String location, String previous, String latest) throws Exception {
        String url = "jdbc:h2:mem:tag_suggestions_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(previous).load().migrate();
            assertThat(JdbcSchemaSupport.tableExists(connection, "host_tag_suggestion_proposal")).isFalse();
            sql.executeUpdate("INSERT INTO tag(id,name,color) VALUES(19,'manual','#123456')");
            sql.executeUpdate("INSERT INTO agent_tag(tag_id,agent_id) VALUES(19,'legacy')");

            var upgraded = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location)
                    .target(latest).load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo(latest);
            assertThat(upgraded.info().current().getChecksum()).isEqualTo(HostTagSuggestionSchema.checksum());
            upgraded.validate();
            assertThat(upgraded.migrate().migrationsExecuted).isZero();
            assertThat(JdbcSchemaSupport.indexExists(connection, "host_tag_suggestion_proposal",
                    "idx_tag_suggestion_proposal_expiry")).isTrue();
            assertThat(JdbcSchemaSupport.indexExists(connection, "host_tag_suggestion_application",
                    "idx_tag_suggestion_application_expiry")).isTrue();
            try (var row = sql.executeQuery("SELECT t.name, t.color FROM tag t JOIN agent_tag a ON a.tag_id=t.id "
                    + "WHERE a.agent_id='legacy'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("name")).isEqualTo("manual");
                assertThat(row.getString("color")).isEqualTo("#123456");
            }

            String proposal = UUID.randomUUID().toString();
            String application = UUID.randomUUID().toString();
            String item = UUID.randomUUID().toString();
            String candidate = UUID.randomUUID().toString();
            sql.executeUpdate("INSERT INTO host_tag_suggestion_proposal VALUES('" + proposal + "',1,CURRENT_TIMESTAMP,'{}')");
            sql.executeUpdate("INSERT INTO host_tag_suggestion_application VALUES('" + application + "','" + proposal
                    + "',1,'digest',CURRENT_TIMESTAMP)");
            sql.executeUpdate("""
                    INSERT INTO host_tag_suggestion_application_item
                        (id, application_id, candidate_id, agent_id, generation, tag_name, status)
                    VALUES ('%s','%s','%s','legacy',1,'manual','PENDING')
                    """.formatted(item, application, candidate));
            assertThrows(SQLException.class, () -> sql.executeUpdate(
                    "UPDATE host_tag_suggestion_application_item SET status='APPLIED' WHERE id='" + item + "'"));
            sql.executeUpdate("DELETE FROM host_tag_suggestion_proposal WHERE id='" + proposal + "'");
            try (var row = sql.executeQuery("SELECT status FROM host_tag_suggestion_application_item WHERE id='" + item + "'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("status")).isEqualTo("PENDING");
            }
            sql.executeUpdate("DELETE FROM host_tag_suggestion_application WHERE id='" + application + "'");
            try (var row = sql.executeQuery("SELECT id FROM host_tag_suggestion_application_item WHERE id='" + item + "'")) {
                assertThat(row.next()).isFalse();
            }
        }
    }
}
