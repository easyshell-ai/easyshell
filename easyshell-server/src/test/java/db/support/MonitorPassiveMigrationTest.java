package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MonitorPassiveMigrationTest {
    @ParameterizedTest
    @CsvSource({"migration,1.2.107,1.2.108", "finalmigration,1.2.78,1.2.79"})
    void extendsBothChainsWithoutPromotingLegacyTelemetry(String chain, String prior, String version) throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:monitor_passive_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        try (var keepAlive = data.getConnection()) {
            String location = "classpath:db/" + chain;
            Flyway.configure().dataSource(data).locations(location).target(prior).load().migrate();
            var jdbc = new JdbcTemplate(data);
            jdbc.update("""
                    INSERT INTO agent(id,hostname,ip,status,cpu_usage,last_heartbeat)
                    VALUES('node','node','192.0.2.9',1,0,CURRENT_TIMESTAMP)
                    """);
            String insert = """
                    INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by)
                    VALUES('source',?,'node',10,1,7)
                    """;
            jdbc.update(insert, "SHELL");
            jdbc.update("""
                    INSERT INTO monitor_trigger(probe_id,probe_version,owner_id,name,metric,comparator,threshold)
                    SELECT id,version,created_by,'old','value','GT',80 FROM monitor_probe
                    """);
            insertLegacyHistory(jdbc);
            var upgrade = Flyway.configure().dataSource(data).locations(location).target(version).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(MonitorPassiveSchema.checksum());
            upgrade.validate();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM agent WHERE id='node' AND cpu_usage=0 AND metric_generation IS NULL
                        AND metric_sample_id IS NULL AND metric_sampled_at IS NULL AND metric_received_at IS NULL
                    """, Integer.class)).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM monitor_trigger WHERE member_state_json IS NULL AND measure_after IS NULL
                        AND window_seconds IS NULL AND window_state_json IS NULL AND window_run_id IS NULL
                    """, Integer.class)).isOne();
            assertThatThrownBy(() -> jdbc.update("UPDATE monitor_trigger SET window_seconds=4"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            jdbc.update(insert, "HEARTBEAT");
            jdbc.update(insert, "CLUSTER");
            assertLegacyDisplayOnly(jdbc);
            assertThatThrownBy(() -> jdbc.update(insert, "UNSUPPORTED")).isInstanceOf(DataIntegrityViolationException.class);
            jdbc.update("INSERT INTO monitor_passive_slot VALUES(7,'slot',1),(8,'slot',2)");
            assertThatThrownBy(() -> jdbc.update("INSERT INTO monitor_passive_slot VALUES(7,'slot',3)"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> jdbc.update("INSERT INTO monitor_passive_slot VALUES(9,'other',1)"))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }

    private static void insertLegacyHistory(JdbcTemplate jdbc) {
        // A full page with no readings must not stop the seed before later sources.
        jdbc.update("""
                INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by)
                SELECT 'empty','PING','node',10,1,7 FROM SYSTEM_RANGE(1,255)
                """);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version,collection_revision)
                VALUES (501,'valid','SHELL','node',10,1,7,8,3),
                       (502,'trusted','SHELL','node',10,1,7,8,3),
                       (503,'legacy healthy','SHELL','node',10,1,7,8,3),
                       (504,'legacy unhealthy','HTTP','node',10,1,7,8,3),
                       (505,'invalid only','SHELL','node',10,1,7,8,3)
                """);
        jdbc.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,collection_revision,status,
                                              evaluation_state,reading_valid,trusted,finished_at)
                VALUES (11,501,8,3,'HEALTHY',  'DONE',TRUE, TRUE, '2026-01-01 10:05:00'),
                       (12,501,7,3,'HEALTHY',  'DONE',TRUE, FALSE,'2026-01-01 10:01:00.123456'),
                       (13,501,8,3,'HEALTHY',  'DONE',FALSE,FALSE,'2026-01-01 10:06:00'),
                       (14,501,8,2,'HEALTHY',  'DONE',TRUE, TRUE, '2026-01-01 10:07:00'),
                       (15,501,8,3,'RUNNING',  NULL,  TRUE, TRUE, NULL),
                       (21,502,8,3,'HEALTHY',  'DONE',FALSE,TRUE, '2026-01-01 10:02:00'),
                       (31,503,8,3,'HEALTHY',  NULL,  FALSE,FALSE,'2026-01-01 10:03:00'),
                       (41,504,8,3,'UNHEALTHY',NULL,  FALSE,FALSE,'2026-01-01 10:04:00'),
                       (51,505,8,3,'UNHEALTHY',NULL,  FALSE,FALSE,'2026-01-01 10:05:00'),
                       (52,505,7,3,'HEALTHY',  NULL,  FALSE,FALSE,'2026-01-01 10:06:00'),
                       (53,505,7,3,'HEALTHY',  'DONE',FALSE,TRUE, '2026-01-01 10:07:00')
                """);
        jdbc.update("""
                INSERT INTO monitor_probe_observation(probe_id,probe_version,run_id,observed_at,metrics_json)
                VALUES (501,8,91,'2026-01-01 11:00:00','{}'),(505,8,92,'2026-01-01 11:00:00','{}')
                """);
    }

    private static void assertLegacyDisplayOnly(JdbcTemplate jdbc) {
        // Match the entire tuple to a run, including its timestamp precision and its own trust flag.
        assertThat(jdbc.queryForList("""
                SELECT r.id FROM monitor_probe p LEFT JOIN monitor_probe_run r
                    ON r.probe_id=p.id AND r.finished_at=p.sample_at AND r.trusted=p.sample_trusted
                    AND r.collection_revision=p.sample_revision AND p.sample_revision=p.collection_revision
                WHERE p.sample_at IS NOT NULL OR p.sample_revision IS NOT NULL OR p.sample_trusted IS NOT FALSE
                ORDER BY r.id
                """, Long.class)).containsExactly(12L, 21L, 31L, 41L);
        assertThat(jdbc.queryForList("""
                SELECT id FROM monitor_probe WHERE coverage_revision IS NOT NULL OR coverage_expected IS NOT NULL
                    OR coverage_count IS NOT NULL OR consume_shell_version IS NOT NULL OR trigger_mode<>'LEGACY'
                """, Long.class)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_observation", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_passive_slot", Integer.class)).isZero();
    }
}
