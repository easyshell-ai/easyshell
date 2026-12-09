package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class InventoryAppearanceMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.62, 1.2.63", "migration, 1.2.91, 1.2.92"})
    void preservesOldAssetsWithDefaultAppearance(String location, String previous, String latest) throws Exception {
        String url = "jdbc:h2:mem:asset_appearance_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var flyway = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location);
            flyway.target(previous).load().migrate();
            sql.executeUpdate("INSERT INTO agent(id,ip,hostname,status) VALUES('existing','192.0.2.1','worker',1)");
            sql.executeUpdate("INSERT INTO cluster(id,name,membership_revision) VALUES(10,'existing',19)");
            sql.executeUpdate("""
                    INSERT INTO host_credential(id,ip,ssh_port,ssh_username,auth_type,provision_status)
                    VALUES(10,'192.0.2.1',22,'root','password','SAVED')
                    """);

            var upgraded = flyway.target(latest).load();
            upgraded.migrate();
            upgraded.validate();
            assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo(latest);
            try (var row = sql.executeQuery("""
                    SELECT a.appearance_icon,a.appearance_color,a.appearance_initialized,
                           c.appearance_icon,c.appearance_color,c.membership_revision,
                           h.appearance_icon,h.appearance_color,h.provision_status
                    FROM agent a, cluster c, host_credential h
                    WHERE a.id='existing' AND c.id=10 AND h.id=10
                    """)) {
                assertThat(row.next()).isTrue();
                for (int column : new int[]{1, 2, 4, 5, 7, 8}) assertThat(row.getString(column)).isNull();
                assertThat(row.getBoolean(3)).isFalse();
                assertThat(row.getLong(6)).isEqualTo(19);
                assertThat(row.getString(9)).isEqualTo("SAVED");
            }
        }
    }
}
