package com.easyshell.server.monitor;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.monitor.service.MonitorProbeService.ProbeInput;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.TemplateH2Database;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.flyway.locations=classpath:db/migration"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = MonitorProbeTransactionTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ManualHttpProbeServiceTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired MonitorProbeService probes;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean TaskService tasks;
    @MockitoBean HostIdentityService identities;
    @MockitoBean CommandRiskEngine risk;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean ChannelMessageRouter channels;

    private final List<HttpServer> servers = new ArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setup() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_test_edge (probe_id BIGINT, run_id BIGINT, target VARCHAR(512))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS monitor_test_run (probe_id BIGINT,run_id BIGINT PRIMARY KEY,valid BOOLEAN)");
        for (String table : List.of("monitor_test_edge", "monitor_test_run", "monitor_probe_observation",
                "monitor_probe_trend", "monitor_metric_point", "monitor_probe_run", "monitor_probe")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("""
                INSERT INTO sys_user(id,status,role,username,password) VALUES(7,1,'USER','collector','hash')
                ON DUPLICATE KEY UPDATE status=1
                """);
    }

    @AfterEach
    void close() {
        release.countDown();
        servers.forEach(server -> server.stop(0));
    }

    @Test
    void fourSlowRequestsFreeWorkersAndManualDemandDuringAnOlderRunGetsExactlyOneFreshSample() throws Exception {
        var started = new CountDownLatch(4);
        var scheduled = probes.create(7L, endpoint(started, null));
        var keyed = probes.create(7L, endpoint(started, "{\"connectionMode\":\"REUSE\"}"));
        probes.create(7L, endpoint(started, null));
        probes.create(7L, endpoint(started, null));
        probes.runNow(keyed.getId(), keyed.getVersion(), "initial");
        probes.tick();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(running()).isEqualTo(4);

        long previous = probes.runs(scheduled.getId(), 1).get(0).id();
        for (int i = 0; i < 8; i++) {
            probes.runNow(scheduled.getId(), scheduled.getVersion());
            probes.runNow(keyed.getId(), keyed.getVersion(), "initial");
            probes.tick();
        }
        var fast = probes.create(7L, endpoint(null, null));
        probes.runNow(fast.getId());
        await().atMost(Duration.ofSeconds(8)).until(() -> probes.latestObservation(fast.getId()).isPresent());
        assertThat(running()).isEqualTo(4);
        assertThat(probes.runs(scheduled.getId(), 10)).hasSize(1);

        release.countDown();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(running()).isZero();
            assertThat(jdbc.queryForList("""
                    SELECT run_intent FROM monitor_probe_run WHERE probe_id=? ORDER BY id
                    """, String.class, scheduled.getId())).containsExactly("SCHEDULED", "MANUAL");
            var latest = probes.latestObservation(scheduled.getId()).orElseThrow();
            assertThat(latest.runId()).isGreaterThan(previous);
            assertThat(latest.metrics().get("status_code").value()).isEqualTo(503);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM monitor_test_edge", Integer.class)).isEqualTo(6);
        });
        assertThat(probes.runs(keyed.getId(), 10)).singleElement()
                .satisfies(run -> assertThat(run.message()).contains("connectionMode=REUSE"));
    }

    @Test
    void queuedFollowUpsCannotSampleAReplacementRevisionOrAnInactiveOwnersTarget() throws Exception {
        var started = new CountDownLatch(2);
        var changed = probes.create(7L, endpoint(started, null));
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(83,1,'USER','other-owner','hash')");
        var revoked = probes.create(83L, endpoint(started, null));
        probes.tick();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        probes.runNow(changed.getId());
        probes.runNow(revoked.getId());
        probes.update(changed.getId(), endpoint(null, null));
        jdbc.update("UPDATE sys_user SET status=0 WHERE id=83");
        release.countDown();
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(running()).isZero();
            assertThat(probes.runs(changed.getId(), 10)).singleElement()
                    .satisfies(run -> assertThat(run.errorCode()).isEqualTo("PROBE_CHANGED"));
            assertThat(probes.runs(revoked.getId(), 10)).hasSize(1);
            assertThat(probes.latestObservation(changed.getId())).isEmpty();
        });
    }

    private int running() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM monitor_probe_run WHERE status='RUNNING'", Integer.class);
    }

    private ProbeInput endpoint(CountDownLatch started, String config) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        servers.add(server);
        var requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                int status = requests.incrementAndGet() == 1 ? 200 : 503;
                if (started != null) {
                    started.countDown();
                    release.await(25, TimeUnit.SECONDS);
                }
                exchange.sendResponseHeaders(status, -1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        return new ProbeInput("network", "HTTP", true, url, config, 60, 30, null, null, null, null);
    }
}
