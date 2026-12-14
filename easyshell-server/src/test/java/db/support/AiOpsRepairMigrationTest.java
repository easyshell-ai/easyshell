package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiOpsRepairMigrationTest {
    @ParameterizedTest
    @CsvSource({"migration, 1.2.100, 1.2.101", "finalmigration, 1.2.71, 1.2.72"})
    void upgradeIsRepeatableAndFencesConcurrentRepairs(String location, String prior, String current) {
        var source = new DriverManagerDataSource("jdbc:h2:mem:ops-repair-" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(source).locations("classpath:db/" + location).target(prior).load().migrate();
        var jdbc = new JdbcTemplate(source);
        jdbc.update("""
                INSERT INTO monitor_probe(name,kind,enabled,target,interval_seconds,timeout_seconds,created_by)
                VALUES ('existing','HTTP',TRUE,'https://example.test',60,10,1)
                """);
        var candidate = Flyway.configure().dataSource(source).locations("classpath:db/" + location).target(current).load();
        assertThat(candidate.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT enabled FROM monitor_probe WHERE name='existing'", Boolean.class)).isTrue();

        String insert = """
                INSERT INTO ai_ops_repair_attempt(
                    incident_id,active_incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,generation,
                    active_agent_id,active_generation,scope_revision,state,intent_json,before_json
                ) VALUES (?,?,?,1,'s',1,'h',1,?,?,'v1','UNKNOWN','{}','[]')
                """;
        jdbc.update(insert, 1L, 1L, "call-1", "h", 1L);
        assertThatThrownBy(() -> jdbc.update(insert, 2L, 2L, "call-2", "h", 1L))
                .isInstanceOf(DuplicateKeyException.class);
        jdbc.update(insert, 2L, 2L, "call-2", null, null);
        assertThatThrownBy(() -> jdbc.update(insert, 2L, 2L, "call-3", null, null))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(candidate.migrate().migrationsExecuted).isZero();
    }
}
