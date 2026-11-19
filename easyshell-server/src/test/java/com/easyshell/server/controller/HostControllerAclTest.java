package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TagService;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

import java.util.List;
import java.util.Optional;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HostControllerAclTest {
    @Mock AgentService agents;
    @Mock AgentRepository agentRepository;
    @Mock HostAclService acl;
    @Mock TagService tags;
    @Mock MetricSnapshotRepository metrics;
    @Mock TaskRepository tasks;
    @Mock ScriptRepository scripts;
    @Mock com.easyshell.server.service.DashboardStatisticsService dashboardStatistics;
    @InjectMocks HostController controller;

    private final Authentication auth = UsernamePasswordAuthenticationToken.authenticated(7L, null, List.of());

    @Test
    void listAndDashboardOnlyIncludeVisibleHosts() throws Exception {
        Agent visible = agent("visible", 1, 50.0);
        Agent hidden = agent("hidden", 1, 100.0);
        when(acl.activeAgentIds(7L)).thenReturn(java.util.Set.of("visible"));
        when(agentRepository.findAllById(any())).thenReturn(List.of(visible, hidden));
        when(agentRepository.dashboardAggregate()).thenReturn(new Object[]{1L, 1L, 0L, 50.0, null, null, 0L, 0L, 0L});

        assertEquals(List.of(visible), controller.list(auth).getData());
        var stats = controller.dashboardStats(auth).getData();
        assertEquals(1, stats.getTotalAgents());
        assertEquals(1, stats.getOnlineAgents());
        assertEquals(50.0, stats.getAvgCpuUsage());
        assertEquals(0, stats.getHighCpuAgents());
        assertEquals("visible", stats.getOnlineAgentDetails().get(0).getId());
        assertFalse(stats.isTasksAvailable());
        assertNull(stats.getRecentTasks());
        assertNull(stats.getTotalTasks());
        assertNull(stats.getTodayTasks());
        assertNull(stats.getTodaySuccessTasks());
        assertNull(stats.getTodayFailedTasks());
        assertNull(stats.getTaskSuccessRate());
        assertFalse(stats.isScriptsAvailable());
        assertNull(stats.getTotalScripts());
        verifyNoInteractions(tasks, scripts);
        var json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL).valueToTree(stats);
        assertTrue(json.has("tasksAvailable"));
        assertFalse(json.get("tasksAvailable").asBoolean());
        for (String field : List.of("totalTasks", "todayTasks", "todaySuccessTasks", "todayFailedTasks", "taskSuccessRate", "recentTasks", "totalScripts")) {
            assertTrue(json.has(field), field);
            assertTrue(json.get(field).isNull(), field);
        }
    }

    @Test
    void dashboardIncludesScopedStatisticsFromTheSharedService() {
        when(acl.activeAgentIds(7L)).thenReturn(java.util.Set.of());
        when(agentRepository.dashboardAggregate()).thenReturn(new Object[]{0L, 0L, 0L, null, null, null, 0L, 0L, 0L});
        var statistics=dashboardStatistics;
        doAnswer(call -> {
            com.easyshell.server.model.vo.DashboardStatsVO stats=call.getArgument(1);
            stats.setTasksAvailable(true);stats.setTotalTasks(3L);
            stats.setScriptsAvailable(true);stats.setTotalScripts(2L);
            return null;
        }).when(statistics).populate(eq(7L),any());
        var stats=controller.dashboardStats(auth).getData();
        assertTrue(stats.isTasksAvailable());assertEquals(3L,stats.getTotalTasks());
        assertTrue(stats.isScriptsAvailable());assertEquals(2L,stats.getTotalScripts());
        verifyNoInteractions(tasks,scripts);
    }

    @Test
    void deniedDetailTagsAndMetricsNeverReadHostData() {
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.detail("hidden", auth)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.agentTags("hidden", auth)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.getMetrics("hidden", "1h", auth)).getCode());
        verifyNoInteractions(agents, tags, metrics);
    }

    @Test
    void allowedDetailReadsHost() {
        Agent host = agent("visible", 0, 0.0);
        when(acl.allowed(7L, "visible", HostAclService.Permission.VIEW)).thenReturn(true);
        when(agents.findById("visible")).thenReturn(Optional.of(host));
        assertSame(host, controller.detail("visible", auth).getData());
    }

    @Test
    void invalidPrincipalFailsClosed() {
        Authentication forged = UsernamePasswordAuthenticationToken.authenticated("7", null, List.of());
        assertEquals(401, assertThrows(BusinessException.class, () -> controller.list(forged)).getCode());
        assertEquals(401, assertThrows(BusinessException.class, () -> controller.dashboardStats(null)).getCode());
        verifyNoInteractions(agents, acl);
    }

    @Test
    void listSerializesHeartbeatAgeWithoutChangingHeartbeat() throws Exception {
        Agent recent = agent("recent", 1, 0.0);
        LocalDateTime heartbeat = LocalDateTime.now().minusSeconds(30);
        recent.setLastHeartbeat(heartbeat);
        Agent missing = agent("missing", 0, 0.0);
        Agent future = agent("future", 1, 0.0);
        future.setLastHeartbeat(LocalDateTime.now().plusMinutes(5));
        when(acl.activeAgentIds(7L)).thenReturn(java.util.Set.of("recent", "missing", "future"));
        when(agentRepository.findAllById(any())).thenReturn(List.of(recent, missing, future));

        var json = new ObjectMapper().findAndRegisterModules()
                .setSerializationInclusion(JsonInclude.Include.NON_NULL)
                .valueToTree(controller.list(auth));
        var hosts = json.get("data");
        assertEquals("recent", hosts.get(0).get("id").asText());
        assertTrue(hosts.get(0).get("lastHeartbeatAgeSeconds").asLong() >= 30);
        assertTrue(hosts.get(0).get("lastHeartbeatAgeSeconds").asLong() < 40);
        assertTrue(hosts.get(1).has("lastHeartbeatAgeSeconds"));
        assertTrue(hosts.get(1).get("lastHeartbeatAgeSeconds").isNull());
        assertTrue(hosts.get(2).get("lastHeartbeatAgeSeconds").asLong() < 0);
        assertEquals(heartbeat, recent.getLastHeartbeat());

        Agent input = new ObjectMapper().readValue("{\"lastHeartbeatAgeSeconds\":123}", Agent.class);
        assertNull(input.getLastHeartbeat());
        assertNull(input.getLastHeartbeatAgeSeconds());
    }

    private static Agent agent(String id, int status, double cpu) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setStatus(status);
        agent.setCpuUsage(cpu);
        return agent;
    }
}
