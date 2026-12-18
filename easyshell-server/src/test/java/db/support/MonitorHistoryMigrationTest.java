package db.support;

import com.easyshell.server.common.time.StorageTime;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MonitorHistoryMigrationTest {
    @ParameterizedTest
    @CsvSource({"migration,1.2.112,1.2.113", "finalmigration,1.2.83,1.2.84"})
    void oldProbesHaveUnprovenHistoryOnlyThroughUpgradeAndNewProbesStartClean(
            String chain, String prior, String version) throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:monitor_history_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (var keepAlive = data.getConnection()) {
            String location = "classpath:db/" + chain;
            Flyway.configure().dataSource(data).locations(location).target(prior).load().migrate();
            var jdbc = new JdbcTemplate(data);
            String insert = """
                    INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,
                        created_at,retention_enabled,retention_days,raw_run_count)
                    VALUES(?,'source','TCP','node',10,1,7,?,FALSE,365,0)
                    """;
            var created = StorageTime.now().minusDays(30).withNano(123456000);
            jdbc.update(insert, 1, created);
            var upgrade = Flyway.configure().dataSource(data).locations(location).target(version).load();
            var before = StorageTime.now().minusSeconds(1);
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            var after = StorageTime.now().plusSeconds(1);
            upgrade.validate();
            var through = jdbc.queryForObject("""
                    SELECT raw_run_pruned_through FROM monitor_probe WHERE id=1 AND raw_run_count=0
                        AND retention_enabled=FALSE AND retention_days=365 AND created_at=?
                        AND raw_run_pruned_from=created_at AND raw_metric_pruned_from=created_at
                        AND raw_metric_pruned_through=raw_run_pruned_through
                    """, LocalDateTime.class, created);
            assertThat(through).isBetween(before, after);

            jdbc.update(insert, 2, after);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_probe WHERE id=2 AND raw_run_pruned_from IS NULL
                        AND raw_run_pruned_through IS NULL AND raw_metric_pruned_from IS NULL
                        AND raw_metric_pruned_through IS NULL
                    """, Integer.class)).isOne();
        }
    }
}
