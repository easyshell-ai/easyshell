package com.easyshell.server.monitor;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MonitorObservationMigrationTest {
    @ParameterizedTest
    @CsvSource({"db/migration,1.2.98,1.2.99", "db/finalmigration,1.2.69,1.2.70"})
    void upgradeKeepsOldProbeAndDefaultsToOptInRetention(String location, String previous, String current) throws Exception {
        String url = "jdbc:h2:mem:monitor_upgrade_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var statement = connection.createStatement()) {
            flyway(url, location, previous).migrate();
            statement.executeUpdate("INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by) "
                    + "VALUES('old','HTTP','http://old.example',60,5,7)");
            statement.executeUpdate("INSERT INTO monitor_probe_run(probe_id,status) VALUES(1,'HEALTHY')");
            statement.executeUpdate("INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double) "
                    + "VALUES(1,1,'status_code',200)");

            Flyway upgraded = flyway(url, location, current);
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
            upgraded.validate();
            assertThat(upgraded.migrate().migrationsExecuted).isZero();
            try (var probe = statement.executeQuery("SELECT * FROM monitor_probe WHERE id=1")) {
                assertThat(probe.next()).isTrue();
                assertThat(probe.getString("name")).isEqualTo("old");
                assertThat(probe.getBoolean("retention_enabled")).isFalse();
                assertThat(probe.getInt("retention_days")).isEqualTo(7);
                assertThat(probe.getBoolean("managed")).isFalse();
            }
            try (var sample = statement.executeQuery("SELECT value_double,probe_version,trusted "
                    + "FROM monitor_metric_point JOIN monitor_probe_run ON monitor_probe_run.id=run_id")) {
                assertThat(sample.next()).isTrue();
                assertThat(sample.getDouble("value_double")).isEqualTo(200);
                assertThat(sample.getObject("probe_version")).isNull();
                assertThat(sample.getBoolean("trusted")).isFalse();
            }
            try (var settings = statement.executeQuery("SELECT cleanup_time FROM monitor_retention_settings")) {
                assertThat(settings.next()).isTrue();
                assertThat(settings.getString("cleanup_time")).isEqualTo("03:00:00");
            }
        }
    }

    private static Flyway flyway(String url, String location, String target) {
        return Flyway.configure().dataSource(url, "sa", "").locations("classpath:" + location)
                .target(target).load();
    }
}
