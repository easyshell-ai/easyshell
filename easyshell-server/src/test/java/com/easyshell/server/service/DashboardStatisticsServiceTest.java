package com.easyshell.server.service;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.DashboardStatsVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DashboardStatisticsServiceTest {
    @Test
    void fillsOnlyCurrentUserScopedStatisticsAndReturnsActualZero() {
        var tasks = mock(TaskAccessQueryRepository.class);
        var scripts = mock(ScriptRepository.class);
        var agents = mock(AgentRepository.class);
        var hosts = mock(HostAclService.class);
        when(hosts.activeAgentIds(7L)).thenReturn(Set.of());
        when(agents.dashboardAggregate()).thenReturn(new Object[]{0L, 0L, 0L, null, null, null, 0L, 0L, 0L});
        when(scripts.countByIsTemplateFalse()).thenReturn(2L);
        when(tasks.dashboard(eq(7L), any()))
                .thenReturn(new TaskAccessQueryRepository.Dashboard(0, 0, 0, 0, 0, List.of()));

        DashboardStatsVO stats = new DashboardStatisticsService(tasks, scripts, agents, hosts).dashboard(7L);

        assertTrue(stats.isTasksAvailable());
        assertTrue(stats.isScriptsAvailable());
        assertEquals(0L, stats.getTotalTasks());
        assertEquals(2L, stats.getTotalScripts());
        assertEquals(List.of(), stats.getRecentTasks());
        verify(scripts).countByIsTemplateFalse();
        verify(tasks).dashboard(eq(7L), any());
    }

    @Test
    void acceptsNativeAggregateWrappedInOneRowArray() {
        var tasks = mock(TaskAccessQueryRepository.class);
        var scripts = mock(ScriptRepository.class);
        var agents = mock(AgentRepository.class);
        var hosts = mock(HostAclService.class);
        when(hosts.activeAgentIds(7L)).thenReturn(Set.of());
        when(agents.dashboardAggregate()).thenReturn(new Object[]{
                new Object[]{2L, 1L, 1L, 50.0, null, null, 0L, 0L, 0L}
        });
        when(scripts.countByIsTemplateFalse()).thenReturn(0L);
        when(tasks.dashboard(eq(7L), any()))
                .thenReturn(new TaskAccessQueryRepository.Dashboard(0, 0, 0, 0, 0, List.of()));

        DashboardStatsVO stats = new DashboardStatisticsService(tasks, scripts, agents, hosts).dashboard(7L);

        assertEquals(2, stats.getTotalAgents());
        assertEquals(1, stats.getOnlineAgents());
        assertEquals(0, stats.getOfflineAgents());
        assertEquals(1, stats.getUnstableAgents());
        assertEquals(50.0, stats.getAvgCpuUsage());
    }

    @Test
    void aggregatesOnlyVisibleAgentsAndKeepsOfflineArithmetic() {
        var tasks = mock(TaskAccessQueryRepository.class);
        var scripts = mock(ScriptRepository.class);
        var agents = mock(AgentRepository.class);
        var hosts = mock(HostAclService.class);
        Agent visible = new Agent();
        visible.setId("visible");
        visible.setStatus(1);
        visible.setCpuUsage(50.0);
        Agent hidden = new Agent();
        hidden.setId("hidden");
        hidden.setStatus(1);
        hidden.setCpuUsage(99.0);
        when(hosts.activeAgentIds(7L)).thenReturn(Set.of("visible"));
        when(agents.findAllById(Set.of("visible"))).thenReturn(List.of(visible, hidden));
        when(agents.dashboardAggregate())
                .thenReturn(new Object[]{2L, 1L, 0L, 50.0, null, null, 0L, 0L, 0L});
        when(scripts.countByIsTemplateFalse()).thenReturn(0L);
        when(tasks.dashboard(eq(7L), any()))
                .thenReturn(new TaskAccessQueryRepository.Dashboard(0, 0, 0, 0, 0, List.of()));

        var stats = new DashboardStatisticsService(tasks, scripts, agents, hosts).dashboard(7L);

        assertEquals(2, stats.getTotalAgents());
        assertEquals(1, stats.getOnlineAgents());
        assertEquals(1, stats.getOfflineAgents());
        assertEquals(50.0, stats.getAvgCpuUsage());
        assertEquals(1, stats.getOnlineAgentDetails().size());
        assertEquals("visible", stats.getOnlineAgentDetails().get(0).getId());
        assertEquals(0L, stats.getTodayTasks());
        assertTrue(stats.getRecentTasks().isEmpty());
    }
}
