package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.*;
import static com.easyshell.server.ai.ops.repair.AiOpsRepairEvidence.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class AiOpsRepairEvidenceTest {
    private final AtomicInteger queries = new AtomicInteger();
    private final AiOpsRepairScope.Binding binding = new AiOpsRepairScope.Binding(41, "test", 19, 93, "host", 7);
    private final LocalDateTime receipt = LocalDateTime.now().minusSeconds(15).truncatedTo(ChronoUnit.MICROS);
    private final AiOpsRepairScope.Scope scope = new AiOpsRepairScope.Scope(
            new com.easyshell.server.model.dto.DispatchProvenance.Incident(19, 1, 93, "first"), "r1", receipt.minusMinutes(1),
            1, "status_code", Map.of(1L, 3L, 2L, 3L), Set.of());
    private JdbcTemplate jdbc;
    private AiOpsRepairEvidence evidence;

    @BeforeEach
    void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "") {
            @Override
            public Connection getConnection() throws SQLException {
                queries.incrementAndGet();
                return super.getConnection();
            }
        });
        evidence = new AiOpsRepairEvidence(jdbc, new ObjectMapper());
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,interval_seconds,timeout_seconds,created_by,version,
                    target_agent_id,target_generation,managed,script_content)
                VALUES(1,'site','HTTP','https://example.org',60,10,41,3,NULL,NULL,FALSE,NULL),
                      (2,'disk','SHELL','host',60,10,41,3,'host',7,TRUE,'df -P /')
                """);
        sample(1, 11, -8, 503);
        sample(2, 12, -8, 90);
    }

    private Frozen freeze() {
        return evidence.freeze(binding, scope,
                List.of(new Condition(2, "value", GT, 80), new Condition(1, "status_code", GTE, 500)),
                List.of(new Condition(1, "status_code", EQ, 200), new Condition(2, "value", LT, 70),
                        new Condition(1, "response_ms", LT, 100)));
    }

    @Test
    void eachStageUsesOneFreshReadAndPostconditionsNeedEveryRunToStartAfterTheReceipt() {
        queries.set(0);
        var frozen = freeze();
        assertThat(queries.get()).isOne();
        assertThat(frozen.baseline()).extracting(Sample::runId, Sample::metric)
                .containsExactly(tuple(12L, "value"), tuple(11L, "status_code"), tuple(11L, "response_ms"));
        sample(2, 13, -5, 95);
        queries.set(0);
        assertThat(evidence.checkPreconditions(binding, scope, frozen)).extracting(Sample::runId)
                .containsExactly(11L, 13L, 11L);
        assertThat(queries.get()).isOne();
        sample(1, 14, 1, 200);
        sample(2, 15, 0, 60);
        assertThat(evidence.checkPostconditions(binding, scope, frozen, receipt)).isEmpty();
        sample(2, 16, 2, 60);
        queries.set(0);
        assertThat(evidence.checkPostconditions(binding, scope, frozen, receipt)).extracting(Sample::runId)
                .containsExactly(14L, 14L, 16L);
        assertThat(queries.get()).isOne();
        jdbc.update("UPDATE monitor_metric_point SET unit='bytes' WHERE run_id=16");
        assertThat(evidence.checkPostconditions(binding, scope, frozen, receipt)).isEmpty();
        jdbc.update("UPDATE monitor_metric_point SET unit='%' WHERE run_id=16");
        jdbc.update("UPDATE monitor_probe SET target='https://different.example.org' WHERE id=1");
        assertThat(evidence.checkPostconditions(binding, scope, frozen, receipt)).isEmpty();
    }

    @Test
    void latestCompletedAttemptCannotBorrowAnOlderSuccessOrAcceptAmbiguousOrStaleEvidence() {
        var frozen = freeze();
        jdbc.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,trusted)
                VALUES(13,1,3,'RUNNING',?,FALSE)
                """, receipt);
        assertThat(evidence.checkPreconditions(binding, scope, frozen)).extracting(Sample::runId)
                .containsExactly(11L, 12L, 11L);
        jdbc.update("UPDATE monitor_probe_run SET finished_at=?,status='FAILED' WHERE id=13", receipt.plusSeconds(1));
        assertThatThrownBy(() -> evidence.checkPreconditions(binding, scope, frozen)).hasMessage("Fresh verified sample required");
        sample(1, 14, 3, 503);
        jdbc.update("DELETE FROM monitor_metric_point WHERE run_id=14 AND metric_key='response_ms'");
        assertThatThrownBy(this::freeze).hasMessage("Fresh verified sample required");
        sample(1, 15, 4, 503);
        point(1, 15, "response_ms", 20, "ms");
        assertThatThrownBy(this::freeze).hasMessage("Fresh verified sample required");
        sample(1, 16, 5, 503);
        jdbc.update("UPDATE monitor_probe SET target_generation=8 WHERE id=2");
        assertThatThrownBy(this::freeze).hasMessage("Fresh verified sample required");
        jdbc.update("UPDATE monitor_probe SET target_generation=7 WHERE id=2");
        sample(2, 17, -300, 95);
        assertThatThrownBy(this::freeze).hasMessage("Fresh verified sample required");
    }

    @Test
    void sendStillRequiresEveryProbeLock() throws SQLException {
        var frozen = freeze();
        try (var connection = jdbc.getDataSource().getConnection(); var lock = connection.createStatement()) {
            connection.setAutoCommit(false);
            lock.executeQuery("SELECT id FROM monitor_probe WHERE id=2 FOR UPDATE").close();
            assertThatThrownBy(() -> evidence.lockProbesForSend(frozen)).hasMessage("Repair monitor changed or busy");
            connection.rollback();
        }
        evidence.lockProbesForSend(frozen);
    }

    private void sample(long probe, long run, int delay, double value) {
        var start = receipt.plusSeconds(delay);
        jdbc.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at,trusted)
                VALUES(?,?,3,'HEALTHY',?,?,TRUE)
                """, run, probe, start, start.plusSeconds(1));
        if (probe == 1) {
            point(probe, run, "status_code", value, "code");
            point(probe, run, "response_ms", 25, "ms");
        } else {
            point(probe, run, "value", value, "%");
        }
    }

    private void point(long probe, long run, String metric, double value, String unit) {
        jdbc.update("""
                INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit) VALUES(?,?,?,?,?)
                """, probe, run, metric, value, unit);
    }
}
