package db.support;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MonitorDispatchMigrationTest {
    @ParameterizedTest
    @CsvSource({"migration,1.2.106,1.2.107", "finalmigration,1.2.77,1.2.78"})
    void protectsUnattributedLegacyStartsAndEnforcesDispatchAndScheduleIdentity(
            String chain, String prior, String current) throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:monitor_dispatch_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
        String location = "classpath:db/" + chain;
        try (var keepAlive = source.getConnection()) {
            Flyway.configure().dataSource(source).locations(location).target(prior).load().migrate();
            var jdbc = new JdbcTemplate(source);
            jdbc.update("""
                    INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by)
                    VALUES(21,'old shell','SHELL','host',60,5,7),(22,'old network','HTTP','http://test',60,5,7)
                    """);
            jdbc.update("""
                    INSERT INTO monitor_probe_run(id,probe_id,probe_version,status)
                    VALUES(31,21,0,'RUNNING'),(32,22,0,'RUNNING')
                    """);
            jdbc.update("INSERT INTO task(id,name,status,timeout_seconds) VALUES('t','old',1,5),('u','other',1,5)");
            jdbc.update("INSERT INTO monitor_probe_dispatch(task_id,evidence_ref) VALUES('t','legacy')");
            var upgrade = Flyway.configure().dataSource(source).locations(location).target(current).load();
            assertThat(upgrade.migrate().migrationsExecuted).isOne();
            assertThat(upgrade.info().current().getChecksum()).isEqualTo(MonitorDispatchSchema.checksum());
            upgrade.validate();
            assertThat(jdbc.queryForList("SELECT id FROM monitor_probe_run WHERE dispatch_state='LEGACY'",
                    Long.class)).containsExactly(31L);
            assertThat(jdbc.queryForObject("SELECT evidence_ref FROM monitor_probe_dispatch WHERE run_id IS NULL",
                    String.class)).isEqualTo("legacy");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM task WHERE id='t'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            String start = """
                    INSERT INTO monitor_probe_run(probe_id,status,scheduled_for)
                    VALUES(21,'RUNNING','2026-01-01 00:00:00')
                    """;
            jdbc.update(start);
            assertThatThrownBy(() -> jdbc.update(start)).isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> jdbc.update("UPDATE monitor_probe_dispatch SET run_id=31 WHERE task_id='t'"))
                    .isInstanceOf(DataIntegrityViolationException.class);
            for (String id : new String[]{"t", "u"}) {
                jdbc.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", id);
                jdbc.update("INSERT INTO task_target_snapshot_item VALUES(?,'host',8)", id);
                jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", id);
                jdbc.update("INSERT INTO job(id,task_id,agent_id,status,target_generation) VALUES(?,?,'host',0,8)", id, id);
            }
            jdbc.update("""
                    UPDATE monitor_probe_dispatch SET run_id=31,job_id='t',agent_id='host',generation=8,
                        send_deadline=CURRENT_TIMESTAMP(6) WHERE task_id='t'
                    """);
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO monitor_probe_dispatch(task_id,evidence_ref,run_id,job_id,agent_id,generation,send_deadline)
                    VALUES('u','duplicate',31,'u','host',8,CURRENT_TIMESTAMP(6))
                    """)).isInstanceOf(DuplicateKeyException.class);
        }
    }
}
