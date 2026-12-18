package com.easyshell.server.monitor;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.ops.AiOpsManagedProbeAccess;
import com.easyshell.server.ai.ops.MonitorSourceFence;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.monitor.controller.MonitorSourceController;
import com.easyshell.server.monitor.controller.MonitorSourceController.Toggle;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.repository.MonitorProbeRepository;
import com.easyshell.server.monitor.service.MonitorCustomReadOnlyScript;
import com.easyshell.server.monitor.service.MonitorDispatchGuard;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.monitor.service.MonitorProbeExecutor;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.monitor.service.MonitorProbeService.ProbeInput;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.monitor.service.MonitorRetentionService;
import com.easyshell.server.monitor.service.MonitorRunCompleted;
import com.easyshell.server.monitor.service.MonitorShellReconciler;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.event.EventListener;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
    @ComponentScan(basePackageClasses = MonitorSourceFence.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*\\.(AiOpsStore|MonitorSourceFence)"))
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
    @Autowired MonitorDispatchGuard guard;
    @Autowired MonitorShellReconciler reconciler;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean TaskService tasks;
    @MockitoBean TaskAccessQueryRepository taskReads;
    @MockitoBean HostIdentityService identities;
    @MockitoBean CommandRiskEngine risk;
    @MockitoBean AiOpsManagedProbeAccess managedAccess;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean ChannelMessageRouter channels;
    @MockitoSpyBean MonitorProbeExecutor executor;

    @BeforeEach
    void clear() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_test_edge (probe_id BIGINT, run_id BIGINT, target VARCHAR(512))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_test_run (probe_id BIGINT,run_id BIGINT PRIMARY KEY,valid BOOLEAN)");
        for (String table : List.of("monitor_test_edge", "monitor_test_run", "monitor_probe_observation", "monitor_probe_trend",
                "monitor_delivery", "monitor_subscription", "monitor_trigger", "ai_ops_signal_state",
                "ai_ops_network_reuse", "ai_ops_network_probe",
                "monitor_metric_point", "monitor_probe_run", "monitor_probe")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("""
                INSERT INTO sys_user(id,status,role,username,password) VALUES(7,1,'USER','collector','hash')
                ON DUPLICATE KEY UPDATE status=1
                """);
        jdbc.update("""
                INSERT INTO agent(id,hostname,ip,status) VALUES('agent-1','node','127.0.0.1',1)
                ON DUPLICATE KEY UPDATE status=1
                """);
        jdbc.update("""
                INSERT INTO host_identity(agent_id,generation,active) VALUES('agent-1',8,1)
                ON DUPLICATE KEY UPDATE generation=8,active=1
                """);
        when(identities.activeGeneration("agent-1")).thenReturn(OptionalLong.of(8));
        when(identities.lock("agent-1")).thenReturn(new HostIdentityService.Identity("agent-1", 8, true));
        when(managedAccess.permits(anyLong(), anyLong(), eq(7L), eq("agent-1"), eq(8L))).thenReturn(true);
        when(managedAccess.permitsAtSend(anyLong(), anyLong(), eq(7L), eq("agent-1"), eq(8L))).thenReturn(true);
        jdbc.update("UPDATE monitor_retention_settings SET cleanup_time='03:00:00',last_cleaned_on=NULL WHERE id=1");
    }

    @ParameterizedTest
    @ValueSource(ints = {503, 200})
    void legacyNotificationsCarryTheCommittedEdgeAndMeasuredFactsToTheProbeCreator(int value) throws Exception {
        var probe = probes.create(7L, network("HTTP", "http://legacy.test", null, ALERT));
        if (value == 200) jdbc.update("UPDATE monitor_probe SET alert_state='FIRING' WHERE id=?", probe.getId());
        doAnswer(invocation -> status(value)).when(executor).execute(any());
        probes.runNow(probe.getId());
        var event = NoticeEvent.monitor(value == 200, "network", "status_code", "GTE", 500, value);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            Long run = jdbc.queryForObject("SELECT MAX(id) FROM monitor_probe_run WHERE probe_id=?", Long.class, probe.getId());
            verify(notifications).monitorAlert(eq(7L), eq(probe.getId()), anyString(), anyString(),
                    eq("monitor:" + probe.getId() + ":" + run), eq(event));
        });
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
            var lastValid = jdbc.queryForObject("""
                    SELECT sample_at FROM monitor_probe
                    WHERE id=? AND sample_revision=collection_revision AND sample_trusted=TRUE
                    """, LocalDateTime.class, probe.getId());
            assertThat(lastValid).isEqualTo(observation.observedAt());
            doAnswer(invocation -> new MonitorProbeExecutor.Outcome("FAILED", "Unavailable", "NO_DATA", Map.of()))
                    .when(executor).execute(argThat(p -> p != null && probe.getId().equals(p.getId())));
            probes.runNow(probe.getId());
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(probes.get(probe.getId()).getLastStatus()).isEqualTo("FAILED"));
            assertThat(jdbc.queryForObject("SELECT sample_at FROM monitor_probe WHERE id=? AND sample_trusted=TRUE",
                    LocalDateTime.class, probe.getId())).isEqualTo(lastValid);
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
        var reading = new MonitorProbeExecutor.Outcome("UNHEALTHY", "Unexpected status", "HTTP_STATUS", Map.of(
                "status_code", new MonitorProbeExecutor.Metric("status_code", 503., "code"),
                "response_ms", new MonitorProbeExecutor.Metric("response_ms", 12., "ms")));
        doAnswer(invocation -> reading).when(executor).execute(argThat(p -> p != null && probe.getId().equals(p.getId())));
        probes.runNow(probe.getId());
        awaitStatus(probe.getId(), "UNKNOWN");
        assertThat(probes.runs(probe.getId(), 5).get(0).errorCode()).isEqualTo("COMPLETION_FAILED");
        assertThat(jdbc.queryForObject("SELECT sample_at FROM monitor_probe WHERE id=?",
                LocalDateTime.class, probe.getId())).isNull();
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
        assertThat(updated.getCollectionRevision()).isEqualTo(probe.getCollectionRevision() + 1);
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
        assertThat(jdbc.queryForObject("""
                SELECT sample_at FROM monitor_probe WHERE id=? AND sample_revision=collection_revision AND sample_trusted=FALSE
                """, LocalDateTime.class, probe.getId())).isNotNull();
        assertThat(probes.latestObservation(probe.getId())).isEmpty();
        verify(taskReads, never()).detail(anyLong(), anyString());
    }

    @Test
    void preBindingCrashIsFrozenUntilTheSendDeadlineAndCannotBindAfterExpiry() {
        var request = new AtomicReference<TaskCreateRequest>();
        var ref = new AtomicReference<String>();
        doAnswer(call -> {
            request.set(call.getArgument(0));
            ref.set(call.getArgument(3));
            return null;
        }).when(tasks).createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString());
        long id = probes.create(7L, shell("echo 42")).getId();
        probes.runNow(id);
        await().until(() -> ref.get() != null);
        jdbc.update("UPDATE monitor_probe_run SET lease_until=NULL,next_check_at=CURRENT_TIMESTAMP(6) WHERE probe_id=?", id);
        reconciler.sweep();
        probes.tick();
        assertThat(probes.runs(id, 10)).singleElement().extracting(MonitorProbeService.RunView::status).isEqualTo("RUNNING");
        assertThatThrownBy(() -> probes.delete(id)).hasMessage("MONITOR_DISPATCH_PENDING");
        assertThat(retention.cleanupBatch(LocalDateTime.now().plusDays(10).withHour(4))).isZero();
        jdbc.update("UPDATE monitor_probe_run SET send_deadline=CURRENT_TIMESTAMP(6) WHERE probe_id=?", id);
        reconciler.sweep();
        awaitStatus(id, "UNKNOWN");
        assertThat(probes.runs(id, 1).get(0).errorCode()).isEqualTo("NOT_DISPATCHED");
        assertThatThrownBy(() -> bind(request.get(), ref.get(), 8)).hasMessage("MONITOR_RUN_NOT_BINDABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_dispatch WHERE evidence_ref=?",
                Integer.class, ref.get())).isZero();
    }

    @Test
    void unknownSendSurvivesLeaseAndCleanupUntilAnAuthoritativeResultAndDuplicateHintsSettleOnce() {
        var probe = probes.create(7L, shell("echo 42"));
        long id = probe.getId();
        String task = queue(probe);
        String job = "job-" + task;
        assertThat(allowed(task, job, 8, 5)).isTrue();
        assertThat(allowed(task, job, 9, 5)).isFalse();
        assertThat(allowed(task, job, 8, 6)).isFalse();
        assertThat(allowed(task, "other", 8, 5)).isFalse();
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=7");
        assertThat(allowed(task, job, 8, 5)).isFalse();
        jdbc.update("UPDATE sys_user SET status=1 WHERE id=7");
        send(task, job, 8);
        jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id=?", job);
        jdbc.update("UPDATE job SET status=6 WHERE id=?", job);
        jdbc.update("UPDATE task SET status=7 WHERE id=?", task);
        jdbc.update("UPDATE monitor_probe_run SET lease_until=NULL WHERE probe_id=?", id);
        reconciler.sweep();
        assertThat(jdbc.queryForObject("SELECT dispatch_state FROM monitor_probe_run WHERE probe_id=?",
                String.class, id)).isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM monitor_probe_dispatch WHERE task_id=?", task))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(retention.cleanupBatch(LocalDateTime.now().plusDays(10).withHour(4))).isZero();
        probes.tick();
        assertThatThrownBy(() -> probes.runNow(id)).hasMessage("MONITOR_PROBE_BUSY");
        result(job, "42", 0);
        // The durable scan alone handles a lost receipt notification.
        jdbc.update("UPDATE monitor_probe_run SET next_check_at=CURRENT_TIMESTAMP(6) WHERE probe_id=?", id);
        reconciler.sweep();
        reconciler.receiptCommitted(job);
        reconciler.receiptCommitted(job);
        awaitStatus(id, "HEALTHY");
        assertThat(count("monitor_test_run", id)).isOne();
        assertThat(count("monitor_metric_point", id)).isOne();
        assertThat(probes.latestObservation(id)).isEmpty();
        verify(taskReads, never()).detail(anyLong(), anyString());
    }

    @Test
    void concurrentManualShellClaimsRejectExcessAndReplayOneKeyAcrossReceiptAndRetry() {
        var sources = IntStream.range(0, 4).mapToObj(i -> probes.create(7L, shell("echo " + i))).toList();
        doAnswer(call -> bind(call.getArgument(0), call.getArgument(3), 8))
                .when(tasks).createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString());
        var requests = sources.stream().map(source -> CompletableFuture.supplyAsync(() -> {
            try {
                probes.runNow(source.getId(), source.getVersion(), "sample-1");
                return 200;
            } catch (BusinessException failure) {
                return failure.getCode();
            }
        })).toList();
        assertThat(requests.stream().map(CompletableFuture::join).toList())
                .containsExactlyInAnyOrder(200, 200, 429, 429);
        var accepted = sources.stream().filter(source -> count("monitor_probe_run", source.getId()) == 1).toList();
        assertThat(accepted).hasSize(2);
        var rejected = sources.stream().filter(source -> !accepted.contains(source)).findFirst().orElseThrow();
        long id = accepted.get(0).getId();
        probes.runNow(id, accepted.get(0).getVersion(), "sample-1");
        assertThatThrownBy(() -> probes.runNow(rejected.getId())).hasMessage("MONITOR_WORKERS_BUSY");
        assertThat(count("monitor_probe_run", rejected.getId())).isZero();
        await().untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_probe_run WHERE dispatch_state='BOUND' AND run_intent='MANUAL'
                """, Integer.class)).isEqualTo(2));
        String task = jdbc.queryForObject("SELECT bound_task_id FROM monitor_probe_run WHERE probe_id=?", String.class, id);
        send(task, "job-" + task, 8);
        result("job-" + task, "1", 0);
        reconciler.sweep();
        awaitStatus(id, "HEALTHY");
        probes.runNow(id, accepted.get(0).getVersion(), "sample-1");
        assertThat(count("monitor_probe_run", id)).isOne();
        probes.runNow(rejected.getId(), rejected.getVersion(), "sample-1");
        await().untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND dispatch_state='BOUND'
                """, Integer.class, rejected.getId())).isOne());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run", Integer.class)).isEqualTo(3);
    }

    @Test
    void keyedNetworkRetryUsesCommittedClaimAndRollsBackBeforeAnyWorkOnFailure() throws Exception {
        var source = probes.create(7L, network("HTTP", "http://key.test", null, null));
        long id = source.getId();
        doAnswer(invocation -> status(200)).when(executor).execute(any());
        assertThatThrownBy(() -> probes.runNow(id, source.getVersion(), " ")).hasMessage("MONITOR_RUN_KEY_INVALID");
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            probes.runNow(id, source.getVersion(), "rolled-back");
            tx.setRollbackOnly();
        });
        await().ignoreException(BusinessException.class)
                .untilAsserted(() -> probes.runNow(id, source.getVersion(), "same-key"));
        awaitEdge(id);
        probes.runNow(id, source.getVersion(), "same-key");
        assertThat(count("monitor_probe_run", id)).isOne();
        verify(executor).execute(any());
        probes.setEnabled(7, id, source.getVersion(), false);
        probes.setEnabled(7, id, source.getVersion() + 1, true);
        assertThatThrownBy(() -> probes.runNow(id, source.getVersion() + 2, "same-key"))
                .hasMessage("MONITOR_RUN_KEY_CONFLICT");
    }

    @Test
    void replayDoesNotExpireItsOwnNetworkLeaseAndNextIntentRecountsAfterTrimming() throws Exception {
        var source = probes.create(7L, network("HTTP", "http://timeout.test", null, null));
        long id = source.getId();
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at)
                SELECT ?,?,'HEALTHY',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6) FROM SYSTEM_RANGE(1,12000)
                """, id, source.getVersion());
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,lease_until,run_intent,intent_key)
                VALUES(?,?,'RUNNING',TIMESTAMPADD(MINUTE,-2,CURRENT_TIMESTAMP(6)),
                       TIMESTAMPADD(MINUTE,-1,CURRENT_TIMESTAMP(6)),'MANUAL',?)
                """, id, source.getVersion(), "manual:" + MonitorProbeEvidenceVerifier.sha256("original"));
        jdbc.update("UPDATE monitor_probe SET raw_run_count=12001 WHERE id=?", id);
        doAnswer(invocation -> status(200)).when(executor).execute(any());

        probes.runNow(id, source.getVersion(), "original");
        assertThat(probes.runs(id, 1).get(0).status()).isEqualTo("RUNNING");
        assertThat(count("monitor_test_run", id)).isZero();
        probes.runNow(id, source.getVersion(), "new");
        awaitEdge(id);
        assertThat(jdbc.queryForList("SELECT valid FROM monitor_test_run WHERE probe_id=? ORDER BY run_id",
                Boolean.class, id)).containsExactly(false, true);
        assertThat(count("monitor_probe_run", id)).isEqualTo(12_000);
        assertThat(jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=?", Long.class, id))
                .isEqualTo(12_000);
        verify(executor).execute(any());
    }

    @Test
    void sourceStopPreservesPreStopEvaluationAndResumeFencesAllDestinationsAtOneBoundary() {
        var controller = new MonitorSourceController(probes);
        var owner = new ActiveUser(7L, "collector");
        var source = probes.create(7L, shell("echo 42"));
        long id = source.getId();
        long version = source.getVersion();
        jdbc.update("""
                UPDATE monitor_probe SET trigger_mode='ACTIVE',consume_shell_version=collection_revision WHERE id=?
                """, id);
        jdbc.update("""
                INSERT INTO monitor_trigger(probe_id,probe_version,owner_id,name,metric,comparator,threshold,
                    enabled,firing,episode,hit_count) VALUES(?,?,7,'first','usage','GT',1,TRUE,TRUE,3,1),
                    (?,?,7,'second','usage','GT',2,FALSE,FALSE,0,0)
                """, id, version, id, version);
        jdbc.update("""
                INSERT INTO monitor_subscription(trigger_id,destination,enabled,authorized_metric,agent_id,generation)
                SELECT id,'NOTIFY:inapp',enabled,'usage','agent-1',8 FROM monitor_trigger
                """);
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,evaluation_state,finished_at)
                VALUES(?,?,'HEALTHY','PENDING',CURRENT_TIMESTAMP(6)),(?,?,'HEALTHY','FAILED',CURRENT_TIMESTAMP(6))
                """, id, version, id, version);
        long last = jdbc.queryForObject("SELECT MAX(id) FROM monitor_probe_run WHERE probe_id=?", Long.class, id);
        for (String edge : List.of("FIRING", "RECOVERED")) {
            jdbc.update("""
                    INSERT INTO monitor_delivery(subscription_id,subscription_version,binding_revision,trigger_version,
                        episode,run_id,edge,payload_json) SELECT id,version,binding_revision,1,3,?,?,'{}'
                    FROM monitor_subscription WHERE enabled=TRUE
                    """, last, edge);
        }
        assertThatThrownBy(() -> controller.enabled(id, new Toggle(null, false), owner))
                .hasMessage("MONITOR_SOURCE_SWITCH_INVALID");
        assertThatThrownBy(() -> controller.enabled(id, new Toggle(version, null), owner))
                .hasMessage("MONITOR_SOURCE_SWITCH_INVALID");
        controller.enabled(id, new Toggle(version, false), owner);
        var stopped = probes.get(id);
        assertThat(stopped.getVersion()).isEqualTo(version + 1);
        assertThat(stopped.isEnabled()).isFalse();
        assertThat(stopped.getNextRunAt()).isNull();
        assertThatThrownBy(() -> probes.runNow(id)).hasMessage("MONITOR_PROBE_DISABLED");
        assertThatThrownBy(() -> probes.setEnabled(7, id, version, true)).hasMessage("MONITOR_PROBE_CHANGED");
        assertThatThrownBy(() -> probes.setEnabled(7, id, version + 1, true)).hasMessage("MONITOR_EVALUATION_PENDING");
        assertThat(jdbc.queryForList("SELECT evaluation_state FROM monitor_probe_run ORDER BY id", String.class))
                .containsExactly("PENDING", "FAILED");
        assertThat(jdbc.queryForList("SELECT after_run_id FROM monitor_trigger", Long.class)).containsOnly(0L);
        assertThat(jdbc.queryForList("SELECT after_run_id FROM monitor_subscription", Long.class)).containsOnly(0L);
        assertThat(jdbc.queryForList("SELECT status FROM monitor_delivery ORDER BY id", String.class))
                .containsExactly("SKIPPED", "PENDING");
        jdbc.update("UPDATE monitor_probe_run SET evaluation_state='DONE' WHERE probe_id=?", id);
        jdbc.update("UPDATE monitor_trigger SET last_run_id=? WHERE enabled=TRUE", last);
        jdbc.update("DELETE FROM monitor_probe_run WHERE id=?", last);
        controller.enabled(id, new Toggle(version + 1, true), owner);
        var resumed = probes.get(id);
        assertThat(resumed.isEnabled()).isTrue();
        assertThat(resumed.getTriggerMode()).isEqualTo("ACTIVE");
        assertThat(resumed.getCollectionRevision()).isEqualTo(source.getCollectionRevision());
        assertThat(jdbc.queryForObject("SELECT consume_shell_version FROM monitor_probe WHERE id=?", Long.class, id))
                .isEqualTo(source.getCollectionRevision());
        for (String table : List.of("monitor_trigger", "monitor_subscription")) {
            assertThat(jdbc.queryForList("SELECT after_run_id FROM " + table, Long.class)).containsExactly(last, last);
            assertThat(jdbc.queryForList("SELECT enabled FROM " + table, Boolean.class))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(jdbc.queryForObject("SELECT episode FROM monitor_trigger WHERE firing=TRUE", Long.class)).isEqualTo(3);
    }

    @Test
    void stopRevokesUnsentAndDoesNotThawAnUnknownSendEvenOnImmediateResume() {
        var pending = probes.create(7L, shell("echo 1"));
        String unsent = queue(pending);
        probes.setEnabled(7, pending.getId(), pending.getVersion(), false);
        assertThat(allowed(unsent, "job-" + unsent, 8, 5)).isFalse();
        probes.setEnabled(7, pending.getId(), pending.getVersion() + 1, true);
        assertThat(allowed(unsent, "job-" + unsent, 8, 5)).isFalse();
        var source = probes.create(7L, shell("echo 2"));
        long id = source.getId();
        String task = queue(source);
        String job = "job-" + task;
        send(task, job, 8);
        jdbc.update("UPDATE job_send_attempt SET state='UNKNOWN' WHERE job_id=?", job);
        reconciler.sweep();
        jdbc.update("UPDATE host_identity SET generation=9 WHERE agent_id='agent-1'");
        probes.setEnabled(7, id, source.getVersion(), false);
        assertThatThrownBy(() -> probes.setEnabled(7, id, source.getVersion() + 1, true))
                .hasMessage("MONITOR_TARGET_CHANGED");
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='agent-1'");
        probes.setEnabled(7, id, source.getVersion() + 1, true);
        assertThatThrownBy(() -> probes.runNow(id)).hasMessage("MONITOR_PROBE_BUSY");
        assertThat(jdbc.queryForObject("SELECT dispatch_state FROM monitor_probe_run WHERE probe_id=?", String.class, id))
                .isEqualTo("UNKNOWN");
        result(job, "2", 0);
        reconciler.receiptCommitted(job);
        awaitStatus(id, "UNKNOWN");
        assertThat(probes.runs(id, 1).get(0).errorCode()).isEqualTo("PROBE_CHANGED");
        assertThat(count("monitor_metric_point", id)).isZero();
        assertThat(count("monitor_test_run", id)).isZero();
    }

    @Test
    void legacyWithoutAResultStaysFrozenAcrossOwnerStopResumeAndCannotBeResent() {
        var source = probes.create(7L, shell("echo 1"));
        long id = source.getId();
        String task = UUID.randomUUID().toString();
        String job = "job-" + task;
        jdbc.update("""
                INSERT INTO task(id,name,status,total_count,created_by,source,script_content,script_type,timeout_seconds)
                VALUES(?,'old monitor',1,1,7,'user','echo 1','shell',5)
                """, task);
        jdbc.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", task);
        jdbc.update("INSERT INTO task_target_snapshot_item VALUES(?,'agent-1',8)", task);
        jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", task);
        jdbc.update("INSERT INTO job(id,task_id,agent_id,status,target_generation) VALUES(?,?,'agent-1',0,8)", job, task);
        jdbc.update("INSERT INTO monitor_probe_dispatch(task_id,evidence_ref) VALUES(?,?)",
                task, "monitor_probe:" + id + ":agent-1:8:legacy");
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,dispatch_state,next_check_at)
                VALUES(?,?,'RUNNING','LEGACY',CURRENT_TIMESTAMP(6))
                """, id, source.getVersion());
        assertThat(allowed(task, job, 8, 5)).isFalse();
        reconciler.sweep();
        probes.setEnabled(7, id, source.getVersion(), false);
        probes.setEnabled(7, id, source.getVersion() + 1, true);
        probes.tick();
        assertThatThrownBy(() -> probes.runNow(id)).hasMessage("MONITOR_PROBE_BUSY");
        assertThat(jdbc.queryForObject("SELECT dispatch_state FROM monitor_probe_run WHERE probe_id=?", String.class, id))
                .isEqualTo("LEGACY");
        verify(tasks, never()).createAndDispatch(any(), anyLong(), any(), anyString());
    }

    @Test
    void sourceSwitchIsOwnerOnlyAndCannotRenewARevisionLockedLegacyGrant() {
        var source = probes.create(7L, network("HTTP", "http://legacy.test", null, ALERT));
        long id = source.getId();
        long version = source.getVersion();
        jdbc.update("""
                INSERT INTO sys_user(id,status,role,username,password) VALUES(8,1,'USER','someone-else','hash')
                ON DUPLICATE KEY UPDATE status=1
                """);
        assertThatThrownBy(() -> probes.setEnabled(8, id, version, false)).hasMessage("MONITOR_PROBE_NOT_FOUND");
        var managed = probes.createManaged(7L, shell(SCRIPT));
        assertThatThrownBy(() -> probes.setEnabled(7, managed.getId(), managed.getVersion(), false))
                .hasMessage("MONITOR_PROBE_NOT_FOUND");
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(19,?,1,TRUE)", id);
        jdbc.update("""
                INSERT INTO ai_ops_network_reuse(plan_id,probe_id,probe_version,endpoint,source_session_id)
                VALUES(19,?,?,?,'approved')
                """, id, version, source.getTarget());
        jdbc.update("""
                INSERT INTO ai_ops_signal_state(plan_id,probe_id,plan_version,probe_version,last_run_id)
                VALUES(19,?,1,?,71)
                """, id, version);
        probes.setEnabled(7, id, version, false);
        assertThatThrownBy(() -> probes.update(id, network("HTTP", source.getTarget(), null, ALERT)))
                .hasMessage("MONITOR_SOURCE_SWITCH_REQUIRED");
        probes.setEnabled(7, id, version + 1, true);
        assertThat(probes.get(id).getVersion()).isEqualTo(version + 2);
        assertThat(jdbc.queryForObject("SELECT probe_version FROM ai_ops_network_reuse WHERE probe_id=?", Long.class, id))
                .isEqualTo(version);
        assertThat(jdbc.queryForObject("SELECT after_run_id FROM ai_ops_signal_state WHERE probe_id=?", Long.class, id))
                .isEqualTo(71);
    }

    @Test
    void aSaturatedShellTargetDoesNotHideAnotherTargetOrNetworkWork() throws Exception {
        var first = probes.create(7L, shell("echo 1"));
        var second = probes.create(7L, shell("echo 2"));
        queue(first);
        queue(second);
        for (int i = 0; i < 10; i++) probes.create(7L, shell("echo 3"));
        when(identities.activeGeneration("agent-2")).thenReturn(OptionalLong.of(4));
        var other = probes.create(7L, new ProbeInput("other", "SHELL", true, "agent-2",
                null, 60, 5, "agent-2", "echo 4", null, null));
        var network = probes.create(7L, network("HTTP", "http://other.test", null, null));
        doAnswer(invocation -> status(200)).when(executor).execute(any());
        doAnswer(call -> null).when(tasks).createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString());
        probes.tick();
        awaitEdge(network.getId());
        awaitStatus(other.getId(), "RUNNING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE dispatch_agent_id='agent-1'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    void expiredSendCannotClaimAndLateResultsCannotProducePoints() {
        var first = probes.create(7L, shell("echo 42"));
        String expired = queue(first);
        jdbc.update("UPDATE monitor_probe_run SET send_deadline=CURRENT_TIMESTAMP(6) WHERE probe_id=?", first.getId());
        jdbc.update("""
                UPDATE monitor_probe_dispatch SET send_deadline=(SELECT send_deadline FROM monitor_probe_run WHERE probe_id=?)
                WHERE task_id=?
                """, first.getId(), expired);
        assertThat(allowed(expired, "job-" + expired, 8, 5)).isFalse();
        var second = probes.create(7L, shell("echo 2"));
        String task = queue(second);
        String job = "job-" + task;
        send(task, job, 8);
        jdbc.update("""
                UPDATE monitor_probe_run SET result_deadline=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                WHERE probe_id=?
                """, second.getId());
        result(job, "2", 0);
        reconciler.receiptCommitted(job);
        awaitStatus(second.getId(), "UNKNOWN");
        assertThat(probes.runs(second.getId(), 1).get(0).errorCode()).isEqualTo("LATE_RESULT");
        assertThat(count("monitor_metric_point", second.getId())).isZero();
        assertThat(jdbc.queryForObject("SELECT result_output FROM job_send_attempt WHERE job_id=?",
                String.class, job)).isEqualTo("2");
    }

    private boolean allowed(String task, String job, long generation, int timeout) {
        return new TransactionTemplate(transactions).execute(tx ->
                guard.allowSend(task, job, "agent-1", generation, timeout));
    }

    private String queue(MonitorProbe probe) {
        doAnswer(call -> bind(call.getArgument(0), call.getArgument(3), 8))
                .when(tasks).createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString());
        probes.runNow(probe.getId());
        await().until(() -> jdbc.queryForObject("""
                SELECT COUNT(*) FROM monitor_probe_run WHERE probe_id=? AND dispatch_state='BOUND'
                """, Integer.class, probe.getId()) == 1);
        return jdbc.queryForObject("SELECT bound_task_id FROM monitor_probe_run WHERE probe_id=?", String.class, probe.getId());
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

        shellJob("65", 8, null);
        MonitorProbe badJob = probes.createManaged(7L, shell(SCRIPT));
        probes.runNow(badJob.getId());
        awaitStatus(badJob.getId(), "FAILED");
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
        assertThat(jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=?", Long.class,
                fresh.getId())).isZero();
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
    void activeCutoverKeepsTrustedEvidenceButOnlyPublishesNewCompletionEvents() throws Exception {
        var probe = probes.create(7L, network("HTTP", "http://cutover.test", null, ALERT));
        long id = probe.getId();
        jdbc.update("UPDATE monitor_probe SET trigger_mode='ACTIVE' WHERE id=?", id);
        var renamed = probes.update(id, new ProbeInput("renamed", "HTTP", true, probe.getTarget(), null, 60, 5,
                null, null, null, ALERT));
        assertThat(renamed.getCollectionRevision()).isEqualTo(probe.getCollectionRevision());
        assertThatThrownBy(() -> probes.update(id, network("HTTP", probe.getTarget(), null, null)))
                .hasMessage("MONITOR_CUTOVER_ACTIVE");
        assertThatThrownBy(() -> probes.delete(id)).hasMessage("MONITOR_CUTOVER_ACTIVE");
        doAnswer(invocation -> status(503)).when(executor).execute(any());
        probes.runNow(id);
        awaitStatus(id, "UNHEALTHY");
        assertThat(count("monitor_test_run", id)).isOne();
        assertThat(count("monitor_test_edge", id)).isZero();
        assertThat(probes.get(id).getAlertState()).isNull();
        assertThat(probes.latestObservation(id)).isPresent();
    }

    @Test
    void idlePlannerUsesOneStatementAndSkipsBothLanesUntilItsWake() {
        jdbc.update("""
                INSERT INTO monitor_probe(name,kind,target,interval_seconds,timeout_seconds,created_by,
                                          enabled,next_run_at,retired_at) VALUES
                ('later','HTTP','http://later.test',60,5,7,TRUE,TIMESTAMPADD(MINUTE,1,CURRENT_TIMESTAMP),NULL),
                ('paused','SHELL','agent-1',60,5,7,FALSE,NULL,NULL),
                ('passive','HEARTBEAT','agent-1',60,5,7,TRUE,NULL,NULL),
                ('gone','HTTP','http://gone.test',60,5,7,TRUE,NULL,CURRENT_TIMESTAMP)
                """);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            probes.tick();
            ReflectionTestUtils.invokeMethod(probes, "scheduledTick");
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) NOT LIKE '%query_statistics%'
                      AND (LOWER(sql_statement) LIKE '%monitor_probe%' OR LOWER(sql_statement) LIKE 'select current_timestamp%')
                    """, Long.class)).isOne();
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
    }

    @Test
    void createAndResumeWakeTheNextScheduledTickEvenWhenAnIdlePollRanBeforeCommit() throws Exception {
        doAnswer(invocation -> status(200)).when(executor).execute(any());
        var paused = probes.create(7L, new ProbeInput("paused", "HTTP", false, "http://paused.test",
                null, 60, 5, null, null, null, null));
        var tx = new TransactionTemplate(transactions);
        var created = tx.execute(status -> {
            var probe = probes.create(7L, network("HTTP", "http://new.test", null, null));
            // A separate connection still sees an idle snapshot and parks the planner.
            CompletableFuture.runAsync(probes::tick).orTimeout(5, TimeUnit.SECONDS).join();
            return probe;
        });
        ReflectionTestUtils.invokeMethod(probes, "scheduledTick");
        awaitEdge(created.getId());
        assertThat(probes.runs(paused.getId(), 1)).isEmpty();

        tx.executeWithoutResult(status -> {
            probes.setEnabled(7, paused.getId(), paused.getVersion(), true);
            CompletableFuture.runAsync(probes::tick).orTimeout(5, TimeUnit.SECONDS).join();
        });
        ReflectionTestUtils.invokeMethod(probes, "scheduledTick");
        awaitEdge(paused.getId());
        assertThat(probes.runs(created.getId(), 5)).hasSize(1);
    }

    @Test
    void dueSlotsSkipOverloadOnceWithoutShiftingTheScheduleOrReplayingGaps() throws Exception {
        var probe = probes.create(7L, network("HTTP", "http://schedule.test", null, null));
        var due = LocalDateTime.now().withNano(0).minusSeconds(125);
        jdbc.update("UPDATE monitor_probe SET next_run_at=? WHERE id=?", due, probe.getId());
        doAnswer(invocation -> status(200)).when(executor).execute(any());
        probes.tick();
        awaitEdge(probe.getId());
        assertThat(probes.get(probe.getId()).getNextRunAt()).isEqualTo(due.plusSeconds(180));
        assertThat(jdbc.queryForList("SELECT scheduled_for FROM monitor_probe_run WHERE probe_id=? ORDER BY id",
                LocalDateTime.class, probe.getId())).containsExactly(due, due.plusSeconds(120));
        assertThat(jdbc.queryForList("SELECT valid FROM monitor_test_run WHERE probe_id=? ORDER BY run_id",
                Boolean.class, probe.getId())).containsExactly(false, true);
    }

    @Test
    void pendingAndFailedEvaluationProtectRunsAndPointsAcrossBothCleanersAndBlockDestructiveEdits() throws Exception {
        var probe = probes.create(7L, network("HTTP", "http://protected.test", null, null));
        long id = probe.getId();
        var old = LocalDateTime.now().minusDays(10);
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at,evaluation_state)
                VALUES(?,0,'HEALTHY',?,?,'PENDING'),(?,0,'HEALTHY',?,?,'FAILED')
                """, id, old, old, id, old, old);
        jdbc.update("""
                INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,recorded_at)
                SELECT probe_id,id,'sample',55,? FROM monitor_probe_run WHERE probe_id=?
                """, old, id);
        jdbc.update("""
                INSERT INTO monitor_probe_run(probe_id,probe_version,status,started_at,finished_at)
                SELECT ?,0,'HEALTHY',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6) FROM SYSTEM_RANGE(1,11998)
                """, id);
        doAnswer(invocation -> status(200)).when(executor).execute(any());
        probes.runNow(id);
        awaitEdge(id);
        assertThat(count("monitor_probe_run", id)).isEqualTo(12_000);
        assertThat(jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=?", Long.class, id))
                .isEqualTo(12_000);
        assertThat(retention.cleanupBatch(LocalDateTime.now().plusDays(1).withHour(4))).isZero();
        assertThat(count("monitor_metric_point", id)).isEqualTo(3);
        assertThatThrownBy(() -> probes.update(id, network("HTTP", "http://elsewhere.test", null, null)))
                .hasMessage("MONITOR_EVALUATION_PENDING");
        assertThatThrownBy(() -> probes.delete(id)).hasMessage("MONITOR_EVALUATION_PENDING");
        jdbc.update("UPDATE monitor_probe_run SET evaluation_state='DONE' WHERE evaluation_state IS NOT NULL");
        assertThat(retention.cleanupBatch(LocalDateTime.now().plusDays(2).withHour(4))).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT raw_run_count FROM monitor_probe WHERE id=?", Long.class, id))
                .isEqualTo(11_998);
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(19,?,1,TRUE)", id);
        assertThatThrownBy(() -> probes.delete(id)).hasMessage("MONITOR_SOURCE_SHARED");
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

    private void shellJob(String value, long generation, Integer exitCode) {
        doAnswer(call -> {
            Task task = bind(call.getArgument(0), call.getArgument(3), generation);
            String job = "job-" + task.getId();
            send(task.getId(), job, generation);
            result(job, value, exitCode);
            reconciler.receiptCommitted(job);
            return task;
        }).when(tasks).createAndDispatch(any(), eq(7L), eq(DispatchAuthority.MONITOR_PROBE), anyString());
    }

    private Task bind(TaskCreateRequest request, String evidence, long generation) {
        String id = UUID.randomUUID().toString();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO task(id,name,status,total_count,created_by,source,script_content,script_type,timeout_seconds)
                    VALUES(?,'monitor',1,1,7,?,?,'shell',?)
                    """, id, MonitorDispatchGuard.SOURCE, request.getScriptContent(), request.getTimeoutSeconds());
            jdbc.update("INSERT INTO task_target_snapshot VALUES(?,1,0)", id);
            jdbc.update("INSERT INTO task_target_snapshot_item VALUES(?,'agent-1',?)", id, generation);
            jdbc.update("UPDATE task_target_snapshot SET completed=1 WHERE task_id=?", id);
            jdbc.update("INSERT INTO job(id,task_id,agent_id,status,target_generation) VALUES(?,?,'agent-1',0,?)",
                    "job-" + id, id, generation);
            guard.bind(id, evidence);
        });
        Task task = new Task();
        task.setId(id);
        return task;
    }

    private void send(String task, String job, long generation) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                            state,started_at,lease_until)
                    VALUES(?,?,?,'agent-1',?,'connection','LEGACY','SEND_STARTED',CURRENT_TIMESTAMP(6),
                            TIMESTAMPADD(SECOND,65,CURRENT_TIMESTAMP(6)))
                    """, job, UUID.randomUUID().toString(), task, generation);
            jdbc.update("UPDATE job SET status=1 WHERE id=?", job);
        });
    }

    private void result(String job, String value, Integer exitCode) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    UPDATE job_send_attempt SET state='RESULT',result_status=2,result_output=?,result_exit_code=?,
                        finished_at=CURRENT_TIMESTAMP(6) WHERE job_id=?
                    """, value, exitCode, job);
            jdbc.update("UPDATE job SET status=2,output=?,exit_code=? WHERE id=?", value, exitCode, job);
            jdbc.update("UPDATE task SET status=2 WHERE id=(SELECT task_id FROM job WHERE id=?)", job);
        });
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
        public void onCompletion(MonitorRunCompleted run) {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(jdbc.queryForObject("SELECT reading_valid FROM monitor_probe_run WHERE id=?",
                    Boolean.class, run.runId())).isEqualTo(run.readingValid());
            jdbc.update("INSERT INTO monitor_test_run VALUES(?,?,?)", run.probeId(), run.runId(), run.readingValid());
        }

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
