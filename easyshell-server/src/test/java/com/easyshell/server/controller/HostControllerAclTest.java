package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.service.AgentRuntimeService;
import com.easyshell.server.service.AgentService;
import com.easyshell.server.security.ActiveUser;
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
    @Mock AgentRuntimeService runtimeService;
    @Mock AgentRepository agentRepository;
    @Mock HostAclService acl;
    @Mock TagService tags;
    @Mock MetricSnapshotRepository metrics;
    @Mock TaskRepository tasks;
    @Mock ScriptRepository scripts;
    @Mock com.easyshell.server.service.DashboardStatisticsService dashboardStatistics;
    @Mock com.easyshell.server.websocket.AgentWebSocketHandler agentSockets;
    @InjectMocks HostController controller;

    private final ActiveUser user = new ActiveUser(7L, "operator");

    @Test
    void listReturnsOnlyVisibleHostsAndDashboardUsesTheResolvedActor() throws Exception {
        Agent visible = agent("visible", 1, 50.0);
        Agent hidden = agent("hidden", 1, 100.0);
        when(acl.activeAgentIds(7L)).thenReturn(java.util.Set.of("visible"));
        when(agentRepository.findAllById(any())).thenReturn(List.of(visible, hidden));
        var stats = new com.easyshell.server.model.vo.DashboardStatsVO();
        stats.setTotalAgents(1);
        when(dashboardStatistics.dashboard(7L)).thenReturn(stats);

        assertEquals(List.of(visible), controller.list(user).getData());
        assertSame(stats, controller.dashboardStats(user).getData());
        verify(dashboardStatistics).dashboard(7L);
        verifyNoInteractions(tasks, scripts);
    }

    @Test
    void deniedDetailTagsAndMetricsNeverReadHostData() {
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.detail("hidden", user)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.agentTags("hidden", user)).getCode());
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.getMetrics("hidden", "1h", user)).getCode());
        verifyNoInteractions(agents, tags, metrics);
    }

    @Test
    void allowedDetailReadsHost() {
        Agent host = agent("visible", 0, 0.0);
        when(acl.canAccess(7L, "visible")).thenReturn(true);
        when(agents.findById("visible")).thenReturn(Optional.of(host));
        when(agentSockets.isAgentConnected("visible")).thenReturn(true);
        assertSame(host, controller.detail("visible", user).getData());
        assertEquals(Boolean.TRUE, host.getConnected());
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
                .valueToTree(controller.list(user));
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
