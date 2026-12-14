package com.easyshell.server.monitor;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeExecutor;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.monitor.service.MonitorProbeService.ProbeInput;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.monitor.service.MonitorRetentionService;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.locations=classpath:db/migration"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = MonitorProbeTransactionTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitorProbeTransactionTest {
    private static final String SCRIPT = MonitorReadOnlyProbeScripts.script("DISK_ROOT_PERCENT");
    private static final String ALERT = "{\"metric\":\"status_code\",\"comparator\":\"GTE\",\"threshold\":500}";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = MonitorProbe.class)
    @EnableJpaRepositories(basePackageClasses = MonitorProbeRepository.class)
    @ComponentScan(basePackageClasses = MonitorProbeService.class)
    static class Config {
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean EdgeListener edgeListener(JdbcTemplate jdbc) { return new EdgeListener(jdbc); }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired MonitorProbeService probes;
    @Autowired MonitorRetentionService retention;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean TaskService tasks;
    @MockitoBean HostIdentityService identities;
    @MockitoBean CommandRiskEngine risk;
    @MockitoBean AiOpsManagedProbeAccess managedAccess;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean ChannelMessageRouter channels;
    @MockitoSpyBean MonitorProbeExecutor executor;

    @BeforeEach
    void clear() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_test_edge (probe_id BIGINT, run_id BIGINT, target VARCHAR(512))");
        for (String table : List.of("monitor_test_edge", "monitor_probe_observation", "monitor_probe_trend",
                "monitor_metric_point", "monitor_probe_run", "monitor_probe")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("UPDATE monitor_retention_settings SET cleanup_time='03:00:00',last_cleaned_on=NULL WHERE id=1");
    }

    @Test
    void negativeHttpAndTcpMeasurementsAreTrustedInTheSameCompletionTransaction() throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        http.start();
        try {
            String url = "http://127.0.0.1:" + http.getAddress().getPort() + "/";
            MonitorProbe probe = probes.create(7L, network("HTTP", url, null, ALERT));
            probes.tick();
            awaitEdge(probe.getId());
            MonitorObservation observation = probes.latestObservation(probe.getId()).orElseThrow();
            assertThat(observation.kind()).isEqualTo("HTTP");
            assertThat(observation.target()).isEqualTo(url);
            assertThat(observation.probeVersion()).isEqualTo(probe.getVersion());
            assertThat(observation.agentId()).isNull();
            assertThat(observation.generation()).isNull();
            assertThat(observation.metrics().get("status_code").value()).isEqualTo(503.0);
            assertThat(observation.alertJson()).isEqualTo(ALERT);
            assertThat(probes.get(probe.getId()).getAlertState()).isEqualTo("FIRING");
            assertThat(probes.runs(probe.getId(), 5).get(0).status()).isEqualTo("UNHEALTHY");
        } finally {
            http.stop(0);
        }

        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        jdbc.update("INSERT INTO monitor_probe(name,kind,target,config_json,interval_seconds,timeout_seconds,created_by) "
                        + "VALUES('old TCP','TCP','127.0.0.1',?,60,5,7)", "{\"port\":" + closedPort + "}");
        MonitorProbe tcp = probes.get(jdbc.queryForObject("SELECT id FROM monitor_probe WHERE name='old TCP'", Long.class));
        assertThat(tcp.isRetentionEnabled()).isFalse();
        probes.runNow(tcp.getId());
        awaitEdge(tcp.getId());
        MonitorObservation negative = probes.latestObservation(tcp.getId()).orElseThrow();
        assertThat(negative.target()).isEqualTo("127.0.0.1:" + closedPort);
        assertThat(negative.metrics().get("success_percent").value()).isZero();
    }

    @Test
    void listenerFailureRollsBackSamplePointsTrendAndEdgeTogether() throws Exception {
        MonitorProbe probe = probes.create(7L, network("HTTP", "http://rollback.test", null, ALERT));
        doAnswer(invocation -> status(503)).when(executor).execute(argThat(p -> p != null && probe.getId().equals(p.getId())));
        probes.runNow(probe.getId());
        awaitStatus(probe.getId(), "UNKNOWN");
        assertThat(probes.runs(probe.getId(), 5).get(0).errorCode()).isEqualTo("COMPLETION_FAILED");
        assertThat(probes.get(probe.getId()).getAlertState()).isNull();
        assertThat(probes.latestObservation(probe.getId())).isEmpty();
        for (String table : List.of("monitor_test_edge", "monitor_metric_point", "monitor_probe_trend")) {
            assertThat(count(table, probe.getId())).isZero();
        }
    }

    @Test
    void lateVersionFailedMissingAndNonFiniteSamplesAreNotPublished() throws Exception {
        MonitorProbe probe = probes.create(7L, network("HTTP", "http://old.test", null, ALERT));
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            if (!finish.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release probe");
            return status(503);
        }).when(executor).execute(argThat(p -> p != null && probe.getId().equals(p.getId())));
        probes.runNow(probe.getId());
        MonitorProbe updated;
        try {
            assertThat(started.await(12, TimeUnit.SECONDS)).isTrue();
            updated = probes.update(probe.getId(), network("HTTP", "http://new.test", null, ALERT));
        } finally {
            finish.countDown();
        }
        assertThat(updated.getVersion()).isGreaterThan(probe.getVersion());
        awaitStatus(probe.getId(), "UNKNOWN");
        assertThat(probes.get(probe.getId()).getLastStatus()).isNull();
        assertThat(probes.latestObservation(probe.getId())).isEmpty();

        for (var outcome : List.of(new MonitorProbeExecutor.Outcome("FAILED", "", "", status(503).metrics()),
                new MonitorProbeExecutor.Outcome("HEALTHY", "", null, Map.of()), status(Double.POSITIVE_INFINITY))) {
            MonitorProbe invalid = probes.create(7L, network("HTTP", "http://invalid.test", null, ALERT));
            doAnswer(invocation -> outcome).when(executor).execute(argThat(p -> p != null && invalid.getId().equals(p.getId())));
            probes.runNow(invalid.getId());
            awaitStatus(invalid.getId(), outcome.metrics().isEmpty() ? "HEALTHY" : "FAILED");
            assertThat(probes.latestObservation(invalid.getId())).isEmpty();
            assertThat(count("monitor_test_edge", invalid.getId())).isZero();
        }
        assertThat(count("monitor_test_edge", probe.getId())).isZero();
    }

    @Test
    void summaryCountsOnlyLiveProbesAndSeparatesEnabledHealthFromAlertState() {
        assertThat(probes.summary()).isEqualTo(new MonitorProbeService.Summary(0, 0, 0, 0, 0));
        jdbc.update("""
                INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by,
                                          enabled,last_status,alert_state,retired_at) VALUES
                ('ok','HTTP','a',60,5,7,TRUE,'HEALTHY','FIRING',NULL),
                ('stale','HTTP','b',60,5,7,TRUE,'STALE',NULL,NULL),
                ('unknown','HTTP','c',60,5,7,TRUE,'UNKNOWN',NULL,NULL),
                ('new','HTTP','d',60,5,7,TRUE,NULL,NULL,NULL),
                ('off','HTTP','e',60,5,7,FALSE,'UNHEALTHY','FIRING',NULL),
                ('old','HTTP','f',60,5,7,FALSE,'FAILED',NULL,CURRENT_TIMESTAMP)
                """);
        assertThat(probes.summary()).isEqualTo(new MonitorProbeService.Summary(5, 4, 1, 2, 1));
    }

    @Test
    void oneManualShellResultCanSupplyMultipleIndependentPathsWithoutProducingRepairEvidence() {
        when(identities.activeGeneration("agent-1")).thenReturn(OptionalLong.of(8));
        shellJob("""
                {"queue":{"length":17,"age":25},"workers":3}
                """, 8, 0);
        var probe = probes.create(7L, new ProbeInput("queue", "SHELL", true, "agent-1", null, 60, 5,
                "agent-1", "read-queue", """
                {"metrics":[{"key":"depth","jsonPath":"$.queue.length"},{"key":"missing","jsonPath":"$.none"},
                            {"key":"age","jsonPath":"$.queue.age","unit":"s"},{"key":"workers","jsonPath":"$.workers"}]}
                """, null));
        probes.runNow(probe.getId());
        awaitStatus(probe.getId(), "HEALTHY");
        assertThat(jdbc.queryForList("""
                SELECT value_double FROM monitor_metric_point WHERE probe_id=? ORDER BY metric_key
                """, Double.class, probe.getId())).containsExactly(25., 17., 3.);
        assertThat(probes.latestObservation(probe.getId())).isEmpty();
    }

    @Test
    void onlyManagedScalarShellWithMatchingJobAndLiveGenerationCanBeTrusted() {
        when(identities.activeGeneration("agent-1")).thenReturn(OptionalLong.of(8));
        when(identities.lock("agent-1")).thenReturn(new HostIdentityService.Identity("agent-1", 8, true));
        assertThatThrownBy(() -> probes.createManaged(7L, shell("echo 65")))
                .isInstanceOf(BusinessException.class).hasMessage("MONITOR_COLLECTOR_REQUIRED");

        shellJob("65.5", 8, 0);
        MonitorProbe manual = probes.create(7L, shell("echo 65.5"));
        probes.runNow(manual.getId());
        awaitStatus(manual.getId(), "HEALTHY");
        assertThat(probes.latestObservation(manual.getId())).isEmpty();

        MonitorProbe managed = probes.createManaged(7L, shell(SCRIPT));
        probes.runNow(managed.getId());
        awaitEdge(managed.getId());
        assertThat(probes.latestObservation(managed.getId()).orElseThrow().metrics().get("usage").value()).isEqualTo(65.5);
        assertThatThrownBy(() -> probes.updateManaged(managed.getId(), shell(SCRIPT + "\n")))
                .isInstanceOf(BusinessException.class).hasMessage("MONITOR_COLLECTOR_REQUIRED");

        for (String invalid : List.of("1e999", "65 66")) {
            shellJob(invalid, 8, 0);
            MonitorProbe badResult = probes.createManaged(7L, shell(SCRIPT));
            probes.runNow(badResult.getId());
            awaitStatus(badResult.getId(), "FAILED");
            assertThat(probes.latestObservation(badResult.getId())).isEmpty();
        }
        shellJob("65", 8, 7);
        MonitorProbe badExit = probes.createManaged(7L, shell(SCRIPT));
        probes.runNow(badExit.getId());
        awaitStatus(badExit.getId(), "FAILED");
        assertThat(probes.latestObservation(badExit.getId())).isEmpty();

        shellJob("65", 7, 0);
        MonitorProbe badJob = probes.createManaged(7L, shell(SCRIPT));
        probes.runNow(badJob.getId());
        awaitStatus(badJob.getId(), "UNKNOWN");
        assertThat(probes.latestObservation(badJob.getId())).isEmpty();
        shellJob("65", 8, 0);
        when(identities.lock("agent-1")).thenReturn(new HostIdentityService.Identity("agent-1", 9, true));
        MonitorProbe changedGeneration = probes.createManaged(7L, shell(SCRIPT));
        probes.runNow(changedGeneration.getId());
        awaitStatus(changedGeneration.getId(), "UNKNOWN");
        assertThat(probes.latestObservation(changedGeneration.getId())).isEmpty();

        probes.retireManaged(managed.getId());
        probes.retireManaged(managed.getId());
        assertThat(probes.get(managed.getId()).isEnabled()).isFalse();
        assertThat(probes.list()).noneMatch(p -> p.getId().equals(managed.getId()));
        assertThat(probes.latestObservation(managed.getId())).isEmpty();
        assertThat(probes.runs(managed.getId(), 10)).hasSize(1);
        assertThatThrownBy(() -> probes.runNow(managed.getId())).isInstanceOf(BusinessException.class);
    }

    @Test
    void customReadingsWakeOnlyWhileEnabledAndNeverBecomeRepairObservations() {
        when(identities.activeGeneration("agent-1")).thenReturn(OptionalLong.of(8));
        when(identities.lock("agent-1")).thenReturn(new HostIdentityService.Identity("agent-1", 8, true));
        when(managedAccess.permits(anyLong(), anyLong(), eq(7L), eq("agent-1"), eq(8L))).thenReturn(true);
        when(managedAccess.permitsAtSend(anyLong(), anyLong(), eq(7L), eq("agent-1"), eq(8L))).thenReturn(true);
        String script = MonitorCustomReadOnlyScript.compile("awk 'NR == 1 { print $1 / 3600 }' /proc/uptime");
        String contract = "{\"metrics\":[{\"key\":\"value\",\"unit\":\"h\",\"jsonPath\":\"$\"}]}";
        String condition = "{\"metric\":\"value\",\"comparator\":\"GT\",\"threshold\":10}";
        var draft = new ProbeInput("Uptime", "SHELL", false, "agent-1", null, 60, 5,
                "agent-1", script, contract, condition);
        shellJob("12.5", 8, 0);
        var monitor = probes.createManaged(7L, draft);
        probes.runNow(monitor.getId(), monitor.getVersion());
        awaitStatus(monitor.getId(), "HEALTHY");
        assertThat(jdbc.queryForList("SELECT run_id FROM monitor_test_edge WHERE probe_id=?", Long.class, monitor.getId()))
                .isEmpty();
        var active = probes.updateManaged(monitor.getId(), new ProbeInput("Uptime", "SHELL", true, "agent-1",
                null, 60, 5, "agent-1", script, contract, condition));
        assertThatThrownBy(() -> probes.runNow(active.getId(), monitor.getVersion()))
                .hasMessage("MONITOR_PLAN_SCOPE_CHANGED");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            probes.runNow(active.getId(), active.getVersion());
            assertThat(jdbc.queryForList("SELECT run_id FROM monitor_test_edge WHERE probe_id=?", Long.class, active.getId()))
                    .isNotEmpty();
        });
        assertThat(probes.latestObservation(active.getId())).isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT trusted FROM monitor_probe_run WHERE probe_id=? AND status='HEALTHY'
                """, Boolean.class, active.getId())).isNotEmpty().containsOnly(false);
    }

    @Test
    void dailyRetentionKeepsNearTermEvidenceAndLongerTrendWhileRemovingRawData() throws Exception {
        assertThat(retention.settings().cleanupTime()).isEqualTo("03:00");
        assertThat(retention.update(new MonitorRetentionService.SettingsInput("04:15")).cleanupTime()).isEqualTo("04:15");
        MonitorProbe fresh = probes.create(7L, network("HTTP", "http://measured.test", null, ALERT));
        assertThat(fresh.isRetentionEnabled()).isTrue();
        assertThat(fresh.getRetentionDays()).isEqualTo(7);
        doAnswer(invocation -> status(503)).when(executor).execute(argThat(p -> p != null && fresh.getId().equals(p.getId())));
        probes.runNow(fresh.getId());
        awaitEdge(fresh.getId());
        var observed = probes.latestObservation(fresh.getId()).orElseThrow();
        MonitorProbe revised = probes.updateRetention(fresh.getId(), new MonitorProbeService.RetentionInput(true, 8));
        assertThat(revised.getRetentionDays()).isEqualTo(8);
        assertThat(revised.getVersion()).isEqualTo(fresh.getVersion());

        MonitorProbe preserved = probes.create(7L, new ProbeInput("preserved", "TCP", false, "localhost",
                "{\"port\":443}", 60, 2, null, null, null, null, false, 1));
        LocalDateTime nextWeek = observed.observedAt().plusDays(9).toLocalDate().atTime(4, 15);
        jdbc.update("INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at) VALUES(?,'HEALTHY',?,?)",
                preserved.getId(), observed.observedAt(), observed.observedAt());
        assertThat(retention.cleanupBatch(nextWeek.minusMinutes(1))).isZero();
        assertThat(retention.cleanupBatch(nextWeek)).isEqualTo(2);
        assertThat(retention.settings().lastCleanedOn()).isEqualTo(nextWeek.toLocalDate());
        assertThat(probes.runs(fresh.getId(), 5)).isEmpty();
        assertThat(probes.series(fresh.getId(), null, observed.observedAt().minusHours(1), nextWeek)).isEmpty();
        assertThat(probes.runs(preserved.getId(), 5)).hasSize(1);
        assertThat(probes.latestObservation(fresh.getId())).contains(observed);
        assertThat(probes.trends(fresh.getId(), "status_code", observed.observedAt().minusHours(1), nextWeek))
                .singleElement().satisfies(trend -> {
                    assertThat(trend.sampleCount()).isEqualTo(1);
                    assertThat(trend.min()).isEqualTo(503.0);
                    assertThat(trend.max()).isEqualTo(503.0);
                });
    }

    @Test
    void retentionDeletesInBoundedBatchesAndRollsUpLegacyPointsOnlyOnce() {
        MonitorProbe probe = probes.create(7L, network("TCP", "localhost", "{\"port\":443}", null));
        LocalDateTime today = LocalDateTime.of(2026, 12, 12, 3, 0);
        LocalDateTime old = today.minusDays(10);
        jdbc.update("INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at) VALUES(?,'HEALTHY',?,?)",
                probe.getId(), old, old);
        long run = probes.runs(probe.getId(), 1).get(0).id();
        jdbc.update("INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,recorded_at) "
                + "SELECT ?,?,'value',sample_value,? FROM SYSTEM_RANGE(1,501) AS numbers(sample_value)",
                probe.getId(), run, old);

        assertThat(retention.cleanupBatch(today)).isEqualTo(500);
        assertThat(retention.settings().lastCleanedOn()).isNull();
        assertThat(count("monitor_metric_point", probe.getId())).isEqualTo(1);
        assertThat(retention.cleanupBatch(today.plusMinutes(1))).isEqualTo(2);
        assertThat(retention.cleanupBatch(today.plusMinutes(2))).isZero();
        assertThat(probes.trends(probe.getId(), "value", old.minusHours(1), today)).singleElement().satisfies(trend -> {
            assertThat(trend.probeVersion()).isEqualTo(-1);
            assertThat(trend.sampleCount()).isEqualTo(501);
            assertThat(trend.mean()).isCloseTo(251, org.assertj.core.data.Offset.offset(1e-9));
        });
    }

    @Test
    void rawLimitLeavesUpgradedHistoryAndCurrentTrendIntact() throws Exception {
        MonitorProbe probe = probes.create(7L, new ProbeInput("preserved", "HTTP", true, "http://limited.test",
                null, 60, 5, null, null, null, ALERT, false, 7));
        LocalDateTime old = LocalDateTime.now().minusDays(2);
        jdbc.update("INSERT INTO monitor_probe_run(probe_id,status,started_at,finished_at) VALUES(?,'HEALTHY',?,?)",
                probe.getId(), old, old);
        jdbc.update("INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at) "
                        + "SELECT ?,?,'HEALTHY',?,? FROM SYSTEM_RANGE(1,12000)",
                probe.getId(), probe.getVersion(), old, old);
        doAnswer(invocation -> status(503)).when(executor).execute(argThat(p -> p != null && probe.getId().equals(p.getId())));
        probes.runNow(probe.getId());
        awaitEdge(probe.getId());
        assertThat(count("monitor_probe_run", probe.getId())).isEqualTo(12_001);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND probe_version IS NULL",
                Long.class, probe.getId())).isEqualTo(1);
        assertThat(count("monitor_probe_trend", probe.getId())).isEqualTo(1);
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void fourWorkersAndSixteenQueueSlotsBoundManualSampling() throws Exception {
        List<Long> ids = IntStream.range(0, 21).mapToObj(i ->
                probes.create(7L, network("HTTP", "http://limit-" + i + ".test", null, null)).getId()).toList();
        var started = new CountDownLatch(4);
        var finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            if (!finish.await(12, TimeUnit.SECONDS)) throw new IllegalStateException("Test did not release probe");
            return status(503);
        }).when(executor).execute(any());

        try {
            ids.subList(0, 20).forEach(probes::runNow);
            assertThat(started.await(12, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE status='RUNNING'", Long.class))
                    .isEqualTo(4);
            assertThatThrownBy(() -> probes.runNow(ids.get(20))).isInstanceOf(BusinessException.class)
                    .hasMessage("MONITOR_WORKERS_BUSY");
        } finally {
            finish.countDown();
        }
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM monitor_test_edge", Long.class)).isEqualTo(20));
    }

    private long count(String table, long probeId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE probe_id=?", Long.class, probeId);
    }

    private void awaitEdge(long id) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(count("monitor_test_edge", id)).isEqualTo(1));
    }

    private void awaitStatus(long id, String status) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(probes.runs(id, 5))
                .singleElement().satisfies(run -> assertThat(run.status()).isEqualTo(status)));
    }

    private void shellJob(String value, long generation, int exitCode) {
        Task task = new Task();
        task.setId("task-monitor");
        task.setStatus(2);
        Job job = new Job();
        job.setAgentId("agent-1");
        job.setTargetGeneration(generation);
        job.setStatus(2);
        job.setExitCode(exitCode);
        job.setOutput(value);
        when(tasks.createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString())).thenReturn(task);
        when(tasks.getTaskDetail(task.getId())).thenReturn(new TaskDetailVO(task, List.of(job), null));
    }

    private static ProbeInput network(String kind, String target, String config, String alert) {
        return new ProbeInput("network", kind, true, target, config, 60, 5, null, null, null, alert);
    }

    private static ProbeInput shell(String script) {
        return new ProbeInput("shell", "SHELL", true, "agent-1", null, 60, 5, "agent-1", script,
                "{\"metrics\":[{\"key\":\"usage\",\"unit\":\"%\"}]}", null);
    }

    private static MonitorProbeExecutor.Outcome status(double code) {
        return new MonitorProbeExecutor.Outcome("UNHEALTHY", "Unexpected status", "HTTP_STATUS",
                Map.of("status_code", new MonitorProbeExecutor.Metric("status_code", code, "code")));
    }

    static class EdgeListener {
        private final JdbcTemplate jdbc;
        EdgeListener(JdbcTemplate jdbc) { this.jdbc = jdbc; }

        @EventListener
        public void onObservation(MonitorObservation observation) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(jdbc.queryForObject("SELECT trusted FROM monitor_probe_run WHERE id=?", Boolean.class,
                    observation.runId())).isEqualTo(observation.trusted());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_metric_point WHERE run_id=?", Long.class,
                    observation.runId())).isEqualTo(observation.metrics().size());
            jdbc.update("INSERT INTO monitor_test_edge(probe_id,run_id,target) VALUES(?,?,?)",
                    observation.probeId(), observation.runId(), observation.target());
            if (observation.target().equals("http://rollback.test")) throw new IllegalStateException("Rollback listener");
        }
    }
}
