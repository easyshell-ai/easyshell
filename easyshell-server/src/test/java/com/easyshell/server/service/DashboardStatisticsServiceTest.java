package com.easyshell.server.service;

import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.AgentBriefVO;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.*;

class DashboardStatisticsServiceTest {
    private static final LocalDateTime NOW = StorageTime.encode(Instant.parse("2026-03-04T11:30:00Z"));
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
    private final TaskAccessQueryRepository tasks = mock(TaskAccessQueryRepository.class);
    private final ScriptRepository scripts = mock(ScriptRepository.class);
    private final AgentWebSocketHandler sockets = mock(AgentWebSocketHandler.class);
    private final DashboardStatisticsService service = new DashboardStatisticsService(tasks, scripts, db, sockets);

    @BeforeEach
    void setUp() {
        when(sockets.isAgentConnected(anyString(), eq(3L))).thenReturn(true);
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'operator','hash','USER',1)");
        var empty = new TaskAccessQueryRepository.TaskStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        when(tasks.dashboard(anyLong(), any())).thenReturn(new TaskAccessQueryRepository.Dashboard(empty, empty, List.of()));
    }

    @Test
    void fillsOnlyCurrentUserScopedStatisticsAndReturnsActualZero() {
        when(scripts.countByIsTemplateFalse()).thenReturn(2L);
        var stats = service.dashboard(7L);
        assertEmptyFleet(stats);
        assertThat(stats.isTasksAvailable()).isTrue();
        assertThat(stats.isScriptsAvailable()).isTrue();
        assertThat(stats.getTotalTasks()).isZero();
        assertThat(stats.getTodayTasks()).isZero();
        assertThat(stats.getTotalScripts()).isEqualTo(2L);
        assertThat(stats.getRecentTasks()).isEmpty();
        verify(scripts).countByIsTemplateFalse();
        verify(tasks).dashboard(eq(7L), any());
    }

    @Test
    void disconnectedGenerationCannotContributeOnlineCountsOrMetrics() {
        host("just-lost", 1, 98., 98., 98.);
        when(sockets.isAgentConnected("just-lost", 3L)).thenReturn(false);
        when(sockets.isAgentConnected("just-lost", 2L)).thenReturn(true);
        var stats = service.dashboardAt(7L, NOW);
        assertThat(stats.getOfflineAgents()).isOne();
        assertThat(stats.getOnlineAgents()).isZero();
        assertThat(stats.getOnlineAgentDetails()).isEmpty();
        assertNoMetrics(stats);
    }

    @Test
    void aggregatesOnlyVisibleAgentsAndKeepsOfflineArithmetic() {
        host("visible", 1, 50., null, null);
        host("offline", 0, 99., 99., 99.);
        host("unstable", 2, 99., 99., 99.);
        host("retired", 1, 99., 99., 99.);
        host("alias", 1, 99., 99., 99.);
        host("missing", 1, 99., 99., 99.);
        host("zero", 1, 99., 99., 99.);
        db.update("UPDATE host_identity SET active=0 WHERE agent_id='retired'");
        db.update("UPDATE host_identity SET agent_id='ALIAS' WHERE agent_id='alias'");
        db.update("DELETE FROM host_identity WHERE agent_id='missing'");
        db.update("UPDATE host_identity SET generation=0 WHERE agent_id='zero'");
        var recent = new Task();
        when(tasks.dashboard(eq(7L), any())).thenReturn(new TaskAccessQueryRepository.Dashboard(
                new TaskAccessQueryRepository.TaskStats(8, 0, 0, 6, 0, 2, 0, 0, 0, 3),
                new TaskAccessQueryRepository.TaskStats(3, 0, 0, 2, 0, 1, 0, 0, 0, 3), List.of(recent)));

        var stats = service.dashboardAt(7L, NOW);
        assertThat(stats.getTotalAgents()).isEqualTo(3);
        assertThat(stats.getOnlineAgents()).isOne();
        assertThat(stats.getOfflineAgents()).isOne();
        assertThat(stats.getUnstableAgents()).isOne();
        assertThat(stats.getOnlineAgentDetails()).extracting(AgentBriefVO::getId).containsExactly("visible");
        assertThat(stats.getOnlineAgentDetails().get(0).getGeneration()).isEqualTo(3L);
        assertThat(stats.getAvgCpuUsage()).isEqualTo(50.);
        assertThat(stats.getHighCpuAgents()).isZero();
        assertThat(stats.getAvgMemUsage()).isNull();
        assertThat(stats.getAvgDiskUsage()).isNull();
        assertThat(stats.getTotalTasks()).isEqualTo(8);
        assertThat(stats.getTodayTasks()).isEqualTo(3);
        assertThat(stats.getTodaySuccessTasks()).isEqualTo(2);
        assertThat(stats.getTodayFailedTasks()).isOne();
        assertThat(stats.getTaskSuccessRate()).isEqualTo(75.);
        assertThat(stats.getSuccessfulTasks()).isEqualTo(6);
        assertThat(stats.getTerminalTasks()).isEqualTo(8);
        assertThat(stats.getRecentTasks()).containsExactly(recent);
    }

    @Test
    void hidesCountsAndDetailsFromMissingOrDisabledActors() {
        host("online", 1, 99., 99., 99.);
        db.update("UPDATE sys_user SET status=0 WHERE id=7");
        assertEmptyFleet(service.dashboardAt(7L, NOW));
        assertEmptyFleet(service.dashboardAt(8L, NOW));
        assertEmptyFleet(service.dashboard(null));
        assertEmptyFleet(service.dashboard(0L));
    }

    @Test
    void keepsLongPeriodHostsOnlineButRejectsStaleSkewedAndUnprovenSamples() {
        var ids = List.of("long", "old-sample", "old-receipt", "future", "skew", "previous", "unknown",
                "blank", "no-id", "no-sample", "no-receipt");
        for (String id : ids) host(id, 1, 99., 99., 99.);
        db.update("UPDATE agent SET last_heartbeat=?,metric_sampled_at=?,metric_received_at=? WHERE id='long'",
                NOW.minusSeconds(100), NOW.minusSeconds(100), NOW.minusSeconds(100));
        db.update("UPDATE agent SET metric_sampled_at=? WHERE id='old-sample'", NOW.minusSeconds(90));
        db.update("UPDATE agent SET metric_sampled_at=?,metric_received_at=? WHERE id='old-receipt'",
                NOW.minusSeconds(89), NOW.minusSeconds(90));
        db.update("UPDATE agent SET metric_received_at=? WHERE id='future'", NOW.plusNanos(1000));
        db.update("UPDATE agent SET metric_sampled_at=?,metric_received_at=? WHERE id='skew'", NOW, NOW.minusSeconds(5).minusNanos(1000));
        db.update("UPDATE agent SET metric_generation=2 WHERE id='previous'");
        db.update("UPDATE agent SET metric_generation=NULL WHERE id='unknown'");
        db.update("UPDATE agent SET metric_sample_id='   ' WHERE id='blank'");
        db.update("UPDATE agent SET metric_sample_id=NULL WHERE id='no-id'");
        db.update("UPDATE agent SET metric_sampled_at=NULL WHERE id='no-sample'");
        db.update("UPDATE agent SET metric_received_at=NULL WHERE id='no-receipt'");

        var stats = service.dashboardAt(7L, NOW);
        assertThat(stats.getTotalAgents()).isEqualTo(ids.size());
        assertThat(stats.getOnlineAgents()).isEqualTo(ids.size());
        assertThat(stats.getOnlineAgentDetails()).hasSize(ids.size()).allSatisfy(detail -> {
            assertThat(detail.getCpuUsage()).as(detail.getId()).isNull();
            assertThat(detail.getMemUsage()).isNull();
            assertThat(detail.getDiskUsage()).isNull();
        });
        assertNoMetrics(stats);
    }

    @Test
    void aggregatesEachValidPercentageFromTheOrderedDetailsAtInclusiveSkewAndExclusiveAgeLimits() {
        host("latest", 1, 100., 80., 90.);
        host("earlier", 1, 80., 100., 100.);
        host("partial", 1, 0., -1., 101.);
        db.update("UPDATE agent SET metric_sampled_at=?,reported_ip='192.0.2.2',connection_ip='192.0.2.3',ip_source='agent' WHERE id='latest'",
                NOW.plusSeconds(5));
        var justFresh = NOW.minusSeconds(90).plusNanos(1000);
        db.update("UPDATE agent SET last_heartbeat=?,metric_sampled_at=?,metric_received_at=? WHERE id='earlier'",
                justFresh, justFresh, justFresh);
        db.update("UPDATE agent SET last_heartbeat=NULL WHERE id='partial'");

        var stats = service.dashboardAt(7L, NOW);
        assertThat(stats.getOnlineAgentDetails()).extracting(AgentBriefVO::getId, AgentBriefVO::getCpuUsage,
                        AgentBriefVO::getMemUsage, AgentBriefVO::getDiskUsage, AgentBriefVO::getIp)
                .containsExactly(tuple("latest", 100., 80., 90., "192.0.2.2"), tuple("earlier", 80., 100., 100., "192.0.2.1"),
                        tuple("partial", 0., null, null, "192.0.2.1"));
        var latest = stats.getOnlineAgentDetails().get(0);
        assertThat(latest.getLastHeartbeat()).isEqualTo(NOW);
        assertThat(latest.getReportedIp()).isEqualTo("192.0.2.2");
        assertThat(latest.getConnectionIp()).isEqualTo("192.0.2.3");
        assertThat(latest.getIpSource()).isEqualTo("agent");
        assertThat(stats.getAvgCpuUsage()).isEqualTo(60.);
        assertThat(stats.getAvgMemUsage()).isEqualTo(90.);
        assertThat(stats.getAvgDiskUsage()).isEqualTo(95.);
        assertThat(stats.getHighCpuAgents()).isOne();
        assertThat(stats.getHighMemAgents()).isOne();
        assertThat(stats.getHighDiskAgents()).isOne();
    }

    private void host(String id, int status, Double cpu, Double mem, Double disk) {
        db.update("""
                INSERT INTO agent(id,hostname,ip,status,last_heartbeat,metric_generation,metric_sample_id,
                                  metric_sampled_at,metric_received_at,cpu_usage,mem_usage,disk_usage)
                VALUES(?,?,'192.0.2.1',?,?,3,'sample',?,?,?,?,?)
                """, id, id, status, NOW, NOW, NOW, cpu, mem, disk);
        db.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,3,1)", id);
    }

    private static void assertEmptyFleet(DashboardStatsVO stats) {
        assertThat(stats.getTotalAgents()).isZero();
        assertThat(stats.getOnlineAgents()).isZero();
        assertThat(stats.getUnstableAgents()).isZero();
        assertThat(stats.getOfflineAgents()).isZero();
        assertThat(stats.getOnlineAgentDetails()).isEmpty();
        assertNoMetrics(stats);
    }

    private static void assertNoMetrics(DashboardStatsVO stats) {
        assertThat(stats.getAvgCpuUsage()).isNull();
        assertThat(stats.getAvgMemUsage()).isNull();
        assertThat(stats.getAvgDiskUsage()).isNull();
        assertThat(stats.getHighCpuAgents()).isZero();
        assertThat(stats.getHighMemAgents()).isZero();
        assertThat(stats.getHighDiskAgents()).isZero();
    }
}
