package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.vo.ClusterDetailVO;
import com.easyshell.server.model.vo.ClusterVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.HostAclService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ClusterMembershipConfirmationTest {
    private static Agent host(String id, String hostname) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setHostname(hostname);
        agent.setIp("10.0.0.1");
        agent.setStatus(1);
        return agent;
    }

    private static OrchestrationRun run(ChatExecutionMode mode, LinkedBlockingQueue<AgentEvent> events) {
        OrchestrationRun run = new OrchestrationRun();
        run.bindSession("session-1", events::add);
        run.bindExecutionMode(mode);
        return run;
    }

    private static String operationId(AgentEvent event) {
        Object value = event.getPlatformOperationData().get("operationId");
        return value == null ? null : value.toString();
    }

    @Test
    void planAndMissingRunCannotRequestAClusterMutation() {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        ClusterManageTool tool = new ClusterManageTool(service, acl);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var bound = tool.forUser(1L, "");

        assertThat(bound.requestAddClusterMembers(3L, List.of("b"))).contains("只能在有效 AI 对话中发起");

        var plan = run(ChatExecutionMode.PLAN, new LinkedBlockingQueue<>());
        assertThat(plan.call(() -> bound.requestAddClusterMembers(3L, List.of("b")))).contains("Plan 模式");
        verifyNoInteractions(service, acl);
    }

    @Test
    void confirmedMutationExecutesTheExactIntentOnce() throws Exception {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        AuditLogService audit = mock(AuditLogService.class);
        var confirmations = new PlatformOperationConfirmationManager(audit);
        ClusterManageTool tool = new ClusterManageTool(service, acl, audit, confirmations);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var bound = tool.forUser(1L, "");

        when(service.getDetail(3L)).thenReturn(ClusterDetailVO.builder().id(3L).name("prod")
                .agents(List.of(host("a", "existing"))).build());
        when(acl.allowed(1L, "b", HostAclService.Permission.VIEW)).thenReturn(true);

        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(ChatExecutionMode.BUILD, events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> bound.requestAddClusterMembers(3L, List.of("b"))));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card).isNotNull();
            assertThat(card.getType()).isEqualTo(AgentEvent.Type.PLATFORM_OPERATION_CONFIRMATION);
            assertThat(card.getPlatformOperationData()).containsEntry("action", "ADD_CLUSTER_MEMBERS")
                    .containsEntry("clusterName", "prod");
            String id = operationId(card);
            assertThat(id).isNotBlank();

            assertThat(confirmations.decide(id, "session-1", 2L, true, "127.0.0.1")).isFalse();
            assertThat(confirmations.decide(id, "session-1", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("已将 1 台主机加入集群");
            assertThat(confirmations.decide(id, "session-1", 1L, true, "127.0.0.1")).isFalse();

            verify(service).addAgents(3L, List.of("b"));
            verify(audit).logSync(1L, "AI", "AI_PLATFORM_ADD_CLUSTER_MEMBERS", "cluster", "3", "b", null, "success");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void confirmedCreationUsesTheConfirmedNameAndActor() throws Exception {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        AuditLogService audit = mock(AuditLogService.class);
        var confirmations = new PlatformOperationConfirmationManager(audit);
        ClusterManageTool tool = new ClusterManageTool(service, acl, audit, confirmations);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var bound = tool.forUser(1L, "");
        when(service.findAll()).thenReturn(List.of());
        when(service.create(any(ClusterRequest.class), eq(1L))).thenReturn(ClusterVO.builder().id(9L).name("edge").build());

        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(ChatExecutionMode.BUILD, events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> bound.requestCreateCluster(" edge ", "desc")));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card).isNotNull();
            assertThat(card.getPlatformOperationData()).containsEntry("target", "edge")
                    .containsEntry("action", "CREATE_CLUSTER");
            String id = operationId(card);
            assertThat(confirmations.decide(id, "session-1", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("已创建集群「edge」");

            ArgumentCaptor<ClusterRequest> request = ArgumentCaptor.forClass(ClusterRequest.class);
            verify(service).create(request.capture(), eq(1L));
            assertThat(request.getValue().getName()).isEqualTo("edge");
            assertThat(request.getValue().getDescription()).isEqualTo("desc");
            verify(audit).logSync(1L, "AI", "AI_PLATFORM_CREATE_CLUSTER", "cluster", "9", "edge", null, "success");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void deletionStopsWhenMembershipChangedAfterConfirmation() throws Exception {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        AuditLogService audit = mock(AuditLogService.class);
        var confirmations = new PlatformOperationConfirmationManager(audit);
        ClusterManageTool tool = new ClusterManageTool(service, acl, audit, confirmations);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var bound = tool.forUser(1L, "");
        when(service.getDetail(3L)).thenReturn(
                ClusterDetailVO.builder().id(3L).name("prod").agents(List.of(host("a", "existing"))).build(),
                ClusterDetailVO.builder().id(3L).name("prod")
                        .agents(List.of(host("a", "existing"), host("b", "added"))).build());

        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(ChatExecutionMode.BUILD, events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> bound.requestDeleteCluster(3L)));
            String id = operationId(events.poll(5, TimeUnit.SECONDS));
            assertThat(confirmations.decide(id, "session-1", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("集群成员在确认后发生变化");
            verify(service, never()).delete(anyLong());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void rejectedConfirmationNeverMutatesTheCluster() throws Exception {
        ClusterService service = mock(ClusterService.class);
        HostAclService acl = mock(HostAclService.class);
        AuditLogService audit = mock(AuditLogService.class);
        var confirmations = new PlatformOperationConfirmationManager(audit);
        ClusterManageTool tool = new ClusterManageTool(service, acl, audit, confirmations);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "users",
                mock(com.easyshell.server.security.LiteUserAccess.class));
        var bound = tool.forUser(1L, "");

        when(service.getDetail(3L)).thenReturn(ClusterDetailVO.builder().id(3L).name("prod")
                .agents(List.of(host("a", "existing"))).build());

        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(ChatExecutionMode.BUILD, events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> bound.requestRemoveClusterMember(3L, "a")));
            String id = operationId(events.poll(5, TimeUnit.SECONDS));
            assertThat(confirmations.decide(id, "session-1", 1L, false, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("不会执行");
            verify(service, never()).removeAgent(anyLong(), anyString());
        } finally {
            executor.shutdownNow();
        }
    }
}
