package com.easyshell.server.ai.tool;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.MetricSnapshot;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.MetricSnapshotRepository;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MonitoringToolTest {
    private final AgentRepository agents = mock(AgentRepository.class);
    private final MetricSnapshotRepository snapshots = mock(MetricSnapshotRepository.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final MonitoringTool tool = new MonitoringTool(agents, snapshots, acl).forUser(7L, "local");

    @Test void dashboardRequiresExactBatchesAndRechecksAllGenerationsAfterTheLastRead() {
        var inventory = new LinkedHashMap<String, Long>();
        for (int i = 0; i <= 500; i++) inventory.put("h" + i, i + 1L);
        var first = List.copyOf(inventory.keySet()).subList(0, 500);
        var tail = List.of("h500");
        when(acl.inventory(7L, null)).thenReturn(inventory);
        when(agents.findAllById(first)).thenReturn(first.stream().map(this::host).toList());
        when(agents.findAllById(tail)).thenReturn(List.of(host("h500")));
        when(acl.matchesGenerations(7L, inventory)).thenReturn(false, true);

        assertThatThrownBy(tool::getDashboardStats).isInstanceOf(BusinessException.class);
        var order = inOrder(acl, agents);
        order.verify(acl).inventory(7L, null);
        order.verify(agents).findAllById(first);
        order.verify(agents).findAllById(tail);
        order.verify(acl).matchesGenerations(7L, inventory);
        assertThat(tool.getDashboardStats()).contains("501", "CPU: N/A").doesNotContain("%");
        when(agents.findAllById(tail)).thenReturn(List.of(host("H500"))).thenReturn(List.of());
        assertThatThrownBy(tool::getDashboardStats).isInstanceOf(BusinessException.class);
        assertThatThrownBy(tool::getDashboardStats).isInstanceOf(BusinessException.class);
        verifyNoInteractions(snapshots);
    }

    @Test void historyPreservesMeasuredZeroAndRejectsAliasesEvenBetweenDisplayedPoints() {
        when(acl.activeGeneration(7L, "h1")).thenReturn(OptionalLong.of(3));
        when(acl.isActiveGeneration(7L, "h1", 3)).thenReturn(true);
        var start = StorageTime.now().minusMinutes(40);
        var history = new ArrayList<MetricSnapshot>();
        for (int i = 0; i < 31; i++) {
            var point = new MetricSnapshot();
            point.setAgentId("h1");
            point.setRecordedAt(start.plusMinutes(i));
            point.setMemUsage(0.0);
            point.setDiskUsage(Double.POSITIVE_INFINITY);
            history.add(point);
        }
        history.get(history.size() - 1).setCpuUsage(42.0);
        when(snapshots.findByAgentIdAndRecordedAtBetweenOrderByRecordedAtAsc(eq("h1"), any(), any()))
                .thenReturn(history);
        var text = tool.getHostMetrics("h1", 1);
        assertThat(text).contains(" | N/A | 0.0% | N/A", " | 42.0% | 0.0% | N/A");
        assertThat(text.lines().filter(line -> line.contains("0.0%"))).hasSize(30);
        history.get(29).setAgentId("H1");
        assertThatThrownBy(() -> tool.getHostMetrics("h1", 1)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(agents);
    }

    @Test void historyAndFallbackAreBothFencedAgainstRotationAndMismatchedIds() {
        when(acl.activeGeneration(7L, "h1")).thenReturn(OptionalLong.of(3));
        when(acl.isActiveGeneration(7L, "h1", 3)).thenReturn(false, false, true);
        var point = new MetricSnapshot();
        point.setAgentId("h1");
        point.setRecordedAt(StorageTime.now().minusMinutes(5));
        when(snapshots.findByAgentIdAndRecordedAtBetweenOrderByRecordedAtAsc(eq("h1"), any(), any()))
                .thenReturn(List.of(point)).thenReturn(List.of());
        when(agents.findById("h1")).thenReturn(Optional.of(host("h1"))).thenReturn(Optional.of(host("h1 ")));
        assertThatThrownBy(() -> tool.getHostMetrics("h1", 1)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tool.getHostMetrics("h1", 1)).isInstanceOf(BusinessException.class);
        var order = inOrder(acl, agents, snapshots);
        order.verify(acl).activeGeneration(7L, "h1");
        order.verify(snapshots).findByAgentIdAndRecordedAtBetweenOrderByRecordedAtAsc(eq("h1"), any(), any());
        order.verify(acl).isActiveGeneration(7L, "h1", 3);
        order.verify(agents).findById("h1");
        order.verify(acl).isActiveGeneration(7L, "h1", 3);
        assertThatThrownBy(() -> tool.getHostMetrics("h1", 1)).isInstanceOf(BusinessException.class);
    }

    private Agent host(String id) {
        var host = new Agent();
        host.setId(id);
        host.setStatus(1);
        host.setCpuUsage(97.0);
        return host;
    }
}
