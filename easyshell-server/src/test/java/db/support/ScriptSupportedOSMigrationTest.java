package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ScriptSupportedOSMigrationTest {
    @ParameterizedTest
    @CsvSource({"finalmigration, 1.2.56, 1.2.61", "migration, 1.2.85, 1.2.90"})
    void upgradesExistingScriptsWithoutAssigningAnOperatingSystem(String location, String previous, String latest)
            throws Exception {
        String url = "jdbc:h2:mem:script_os_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var sql = connection.createStatement()) {
            var flyway = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/" + location);
            flyway.target(previous).load().migrate();
            sql.executeUpdate("""
                    INSERT INTO script(id,name,content,script_type,is_public,is_template,version)
                    VALUES(1,'saved script','echo old','bash',true,false,2)
                    """);

            var upgraded = flyway.target(latest).load();
            upgraded.migrate();
            assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo(latest);
            upgraded.validate();
            try (var row = sql.executeQuery("SELECT content, version, supported_os FROM script WHERE id=1")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString("content")).isEqualTo("echo old");
                assertThat(row.getInt("version")).isEqualTo(2);
                assertThat(row.getString("supported_os")).isEmpty();
            }
        }
    }
}
