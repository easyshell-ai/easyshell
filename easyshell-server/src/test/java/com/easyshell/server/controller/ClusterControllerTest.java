package com.easyshell.server.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterAgentRequest;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.AgentConnectionProbe;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.classification.RuleModels.RuleStatus;
import com.easyshell.server.service.classification.RuleModels.Summary;
import com.easyshell.server.service.classification.RuleRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClusterControllerTest {
    private final ClusterService clusters = mock(ClusterService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final HostAclService acl = mock(HostAclService.class);
    private final ClusterAgentRepository members = mock(ClusterAgentRepository.class);
    private final RuleRepository rules = mock(RuleRepository.class);
    private final AgentConnectionProbe connections = mock(AgentConnectionProbe.class);
    private final HttpServletRequest http = mock(HttpServletRequest.class);
    private final ClusterController controller = new ClusterController(clusters, audit, acl, members, rules, connections);
    private final ActiveUser user = new ActiveUser(1L, "user-1");

    @Test
    void listAndDetailExposeOnlyViewableMembersAndCounts() {
        Agent visible = agent("visible");
        Agent hidden = agent("hidden");
        when(members.findByClusterId(9L)).thenReturn(List.of(member("visible"), member("hidden")));
        when(clusters.getDetail(9L)).thenAnswer(inv -> ClusterDetailVO.builder().id(9L).agents(List.of(visible, hidden)).build());
        when(clusters.findAll()).thenReturn(List.of(ClusterVO.builder().id(9L).agentCount(2).build()));
        when(acl.canAccess(1L, "visible")).thenReturn(true);

        assertEquals(1, controller.list(user).getData().get(0).getAgentCount());
        assertEquals(List.of(visible), controller.detail(9L, user).getData().getAgents());
        assertEquals(false, visible.getConnected());
        assertNull(hidden.getConnected());
    }

    @Test
    void listAndDetailExposeRuleSummaryOnlyForRuleClusters() {
        var summary = new Summary("RULE", RuleStatus.PAUSED, null, null, null);
        when(clusters.findAll()).thenReturn(List.of(ClusterVO.builder().id(9L).build(), ClusterVO.builder().id(10L).build()));
        when(clusters.getDetail(9L)).thenReturn(ClusterDetailVO.builder().id(9L).agents(List.of()).build());
        when(clusters.getDetail(10L)).thenReturn(ClusterDetailVO.builder().id(10L).agents(List.of()).build());
        when(rules.summaries(List.of(9L, 10L))).thenReturn(Map.of(9L, summary));
        when(rules.summaries(List.of(9L))).thenReturn(Map.of(9L, summary));

        var listed = controller.list(user).getData();
        assertEquals(summary, listed.get(0).getRuleSummary());
        assertNull(listed.get(1).getRuleSummary());
        assertEquals(summary, controller.detail(9L, user).getData().getRuleSummary());
        assertNull(controller.detail(10L, user).getData().getRuleSummary());
        verify(rules).summaries(List.of(9L, 10L));
    }

    @Test
    void listDerivesResourceSummaryFromVisibleMembers() {
        Agent visible = agent("visible");
        visible.setStatus(1);
        visible.setCpuUsage(20.0);
        visible.setMemUsage(40.0);
        visible.setDiskUsage(60.0);
        Agent hidden = agent("hidden");
        hidden.setStatus(1);
        hidden.setCpuUsage(90.0);
        hidden.setMemUsage(90.0);
        hidden.setDiskUsage(90.0);
        when(members.findByClusterId(9L)).thenReturn(List.of(member("visible"), member("hidden")));
        when(clusters.getDetail(9L)).thenAnswer(inv -> ClusterDetailVO.builder().id(9L).agents(List.of(visible, hidden)).build());
        when(clusters.findAll()).thenReturn(List.of(ClusterVO.builder().id(9L).agentCount(2).build()));
        when(acl.canAccess(1L, "visible")).thenReturn(true);
        when(connections.isConnected("visible")).thenReturn(true);

        ClusterVO result = controller.list(user).getData().get(0);
        assertEquals(1, result.getAgentCount());
        assertEquals(1, result.getOnlineAgentCount());
        assertEquals(20.0, result.getAvgCpuUsage());
        assertEquals(40.0, result.getAvgMemUsage());
        assertEquals(60.0, result.getAvgDiskUsage());
    }

    @Test
    void disconnectedHostIsCountedAsOfflineEvenWhenItsLastHeartbeatWasOnline() {
        Agent connected = agent("live");
        Agent disconnected = agent("lost");
        connected.setStatus(0);
        disconnected.setStatus(1);
        when(members.findByClusterId(9L)).thenReturn(List.of(member("live"), member("lost")));
        when(clusters.getDetail(9L)).thenAnswer(inv ->
                ClusterDetailVO.builder().id(9L).agents(List.of(connected, disconnected)).build());
        when(clusters.findAll()).thenReturn(List.of(ClusterVO.builder().id(9L).build()));
        when(acl.canAccess(eq(1L), anyString())).thenReturn(true);
        when(connections.isConnected("live")).thenReturn(true);

        var listing = controller.list(user).getData().get(0);
        assertEquals(2, listing.getAgentCount());
        assertEquals(1, listing.getOnlineAgentCount());
        var roster = controller.detail(9L, user).getData().getAgents();
        assertEquals(List.of(true, false), roster.stream().map(Agent::getConnected).toList());
    }

    @Test
    void incompleteMembershipFailsClosed() {
        when(members.findByClusterId(9L)).thenReturn(List.of(member("missing")));
        when(clusters.getDetail(9L)).thenReturn(ClusterDetailVO.builder().id(9L).agents(List.of()).build());
        when(clusters.findAll()).thenReturn(List.of(ClusterVO.builder().id(9L).agentCount(1).build()));
        assertEquals(503, assertThrows(BusinessException.class, () -> controller.detail(9L, user)).getCode());
        assertEquals(503, assertThrows(BusinessException.class, () -> controller.list(user)).getCode());
    }

    @Test
    void batchChecksEveryTargetBeforeWriting() {
        when(acl.canAccess(1L, "a")).thenReturn(true);
        ClusterAgentRequest request = new ClusterAgentRequest(); request.setAgentIds(List.of("a", "b"));
        assertEquals(403, assertThrows(BusinessException.class, () -> controller.addAgents(9L, request, user, http)).getCode());
        verify(clusters, never()).addAgents(anyLong(), anyList());
        verifyNoInteractions(audit);
    }

    @Test
    void authorizedBatchIsDispatchedAfterAllChecks() {
        when(acl.canAccess(1L, "a")).thenReturn(true);
        when(acl.canAccess(1L, "b")).thenReturn(true);
        ClusterAgentRequest request = new ClusterAgentRequest(); request.setAgentIds(List.of("a", "b"));
        controller.addAgents(9L, request, user, http);
        var order = inOrder(acl, clusters);
        order.verify(acl).canAccess(1L, "a");
        order.verify(acl).canAccess(1L, "b");
        order.verify(clusters).addAgents(9L, List.of("a", "b"));
    }

    @Test
    void validLiteAccountCanRemoveRetiredMemberAndDeleteItsCluster() {
        controller.removeAgent(9L, "retired", user, http);
        controller.delete(9L, user, http);
        verify(clusters).removeAgent(9L, "retired");
        verify(clusters).delete(9L);
        verifyNoInteractions(acl, members);
        verify(audit).log(eq(1L), eq("user-1"), eq("REMOVE_CLUSTER_AGENT"), eq("cluster"), eq("9"), eq("retired"), any(), eq("success"));
        verify(audit).log(eq(1L), eq("user-1"), eq("DELETE_CLUSTER"), eq("cluster"), eq("9"), isNull(), any(), eq("success"));
    }

    @Test
    void cleanupPreservesCentralMissingClusterRejectionWithoutSuccessAudit() {
        doThrow(new BusinessException(404, "Cluster not found")).when(clusters).removeAgent(9L, "retired");
        doThrow(new BusinessException(404, "Cluster not found")).when(clusters).delete(9L);
        assertEquals(404, assertThrows(BusinessException.class, () -> controller.removeAgent(9L, "retired", user, http)).getCode());
        assertEquals(404, assertThrows(BusinessException.class, () -> controller.delete(9L, user, http)).getCode());
        verifyNoInteractions(acl, members, audit);
    }

    @Test
    void byAgentReturnsOnlyThatHostsClusters() {
        when(acl.canAccess(1L, "a")).thenReturn(true);
        ClusterAgent membership = member("a");
        membership.setClusterId(9L);
        when(members.findByAgentId("a")).thenReturn(List.of(membership));
        when(clusters.findAll()).thenReturn(List.of(
                ClusterVO.builder().id(9L).name("nine").build(),
                ClusterVO.builder().id(10L).name("ten").build()));

        assertEquals(List.of(9L), controller.byAgent("a", user).getData().stream()
                .map(ClusterVO::getId).toList());
    }

    @Test
    void byAgentRequiresHostAccess() {
        assertEquals(403, assertThrows(BusinessException.class,
                () -> controller.byAgent("a", user)).getCode());
        verifyNoInteractions(members);
    }

    @Test
    void updateReturnsFilteredCount() {
        when(members.findByClusterId(9L)).thenReturn(List.of(member("a")));
        when(clusters.getDetail(9L)).thenReturn(ClusterDetailVO.builder().id(9L).agents(List.of(agent("a"))).build());
        when(clusters.update(eq(9L), any())).thenReturn(ClusterVO.builder().agentCount(1).build());
        ClusterRequest request = new ClusterRequest(); request.setName("name");
        assertEquals(0, controller.update(9L, request, user, http).getData().getAgentCount());
    }

    private Agent agent(String id) { Agent agent = new Agent(); agent.setId(id); return agent; }
    private ClusterAgent member(String id) { ClusterAgent member = new ClusterAgent(); member.setAgentId(id); return member; }

    @Test
    void batchCustomFieldValuesAreForwardedAndDetailValuesAreAclFiltered() {
        when(acl.canAccess(1L, "a")).thenReturn(true);
        ClusterAgentRequest request = new ClusterAgentRequest();
        request.setAgentIds(List.of("a"));
        request.setFieldValues(java.util.Map.of("10", "prod"));
        controller.addAgents(9L, request, user, http);
        verify(clusters).addAgents(9L, List.of("a"), java.util.Map.of("10", "prod"));

        Agent visible = agent("a");
        Agent hidden = agent("b");
        when(members.findByClusterId(9L)).thenReturn(List.of(member("a"), member("b")));
        when(acl.canAccess(1L, "a")).thenReturn(true);
        when(clusters.getDetail(9L)).thenReturn(ClusterDetailVO.builder().id(9L)
                .agents(List.of(visible, hidden))
                .memberFieldValues(java.util.Map.of(
                        "a", java.util.Map.of("10", "prod"),
                        "b", java.util.Map.of("10", "secret")))
                .build());
        var detail = controller.detail(9L, user).getData();
        assertEquals(java.util.Map.of("a", java.util.Map.of("10", "prod")), detail.getMemberFieldValues());
    }

    @Test
    void batchFieldUpdateAndBatchRemoveForwardAuthorizedIntent() {
        when(acl.canAccess(1L, "a")).thenReturn(true);
        var update = new ClusterAgentRequest();
        update.setAgentIds(List.of("a"));
        update.setFieldValues(java.util.Map.of("10", "prod"));
        controller.updateAgentFieldValues(9L, update, user, http);
        verify(clusters).updateAgentFieldValues(9L, List.of("a"), java.util.Map.of("10", "prod"));

        var remove = new ClusterAgentRequest();
        remove.setAgentIds(List.of("a", "b"));
        controller.removeAgents(9L, remove, user, http);
        verify(clusters).removeAgents(9L, List.of("a", "b"));
    }
}
