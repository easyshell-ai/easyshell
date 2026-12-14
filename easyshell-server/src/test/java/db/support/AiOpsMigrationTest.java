package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AiOpsMigrationTest {
    @ParameterizedTest
    @CsvSource({"migration, 1.2.98, 1.2.100, 1.2.103, 1.2.104", "finalmigration, 1.2.69, 1.2.71, 1.2.74, 1.2.75"})
    void upgradesWithExistingProbeAndFiringIncident(String location, String prior, String current, String correlated,
                                                     String nativeMonitors)
            throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:ops-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var before = Flyway.configure().dataSource(dataSource).locations("classpath:db/" + location).target(prior).load();
        before.migrate();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.update("""
                INSERT INTO monitor_probe(name,kind,target,enabled,interval_seconds,timeout_seconds,created_by,
                    created_at,updated_at,version)
                VALUES('old','HTTP','https://example.test/',TRUE,60,10,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0)
                """);
        var candidate = Flyway.configure().dataSource(dataSource).locations("classpath:db/" + location).target(current).load();
        assertThat(candidate.migrate().migrationsExecuted).isEqualTo(2);
        try (var connection = dataSource.getConnection()) {
            AiOpsSchema.verify(connection);
        }
        assertThat(jdbc.queryForObject("SELECT enabled FROM monitor_probe WHERE name='old'", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT retention_enabled FROM monitor_probe WHERE name='old'", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_incident", Long.class)).isZero();
        assertThat(candidate.migrate().migrationsExecuted).isZero();

        jdbc.update("""
                INSERT INTO ai_ops_incident(plan_id,rule_id,probe_id,probe_version,binding_version,actor_id,target,
                    agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(1,2,3,0,1,1,'a','a',4,'FIRING','open-session','{}','{}','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        var related = Flyway.configure().dataSource(dataSource).locations("classpath:db/" + location)
                .target(correlated).load();
        assertThat(related.migrate().migrationsExecuted).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                SELECT i.session_id FROM ai_ops_fault_group g JOIN ai_ops_incident i ON i.id=g.incident_id
                WHERE g.plan_id=1 AND g.root_rule_id=2 AND g.agent_id='a' AND g.generation=4 AND g.correlated=FALSE
                """, String.class)).isEqualTo("open-session");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_fault_signal", Long.class)).isZero();
        assertThat(related.migrate().migrationsExecuted).isZero();

        var owned = Flyway.configure().dataSource(dataSource).locations("classpath:db/" + location)
                .target(nativeMonitors).load();
        assertThat(owned.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_native_monitor", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_native_monitor_change", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM ai_ops_incident WHERE id=1", String.class)).isEqualTo("FIRING");
        assertThat(jdbc.queryForObject("SELECT enabled FROM monitor_probe WHERE name='old'", Boolean.class)).isTrue();
    }
}
