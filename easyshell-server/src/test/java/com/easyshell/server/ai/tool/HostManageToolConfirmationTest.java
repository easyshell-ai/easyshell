package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.dto.HostProvisionRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.HostCredentialVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.HostLifecycleService;
import com.easyshell.server.service.HostProvisionService;
import com.easyshell.server.service.HostUninstallService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HostManageToolConfirmationTest {
    private static final String PRIVATE_KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nsecret-material\n-----END OPENSSH PRIVATE KEY-----";

    private HostProvisionService provision;
    private UserRepository users;
    private HostLifecycleService lifecycle;
    private AgentRepository agents;
    private AttachmentService attachments;
    private PlatformOperationConfirmationManager confirmations;
    private HostManageTool tool;

    private void setUp() {
        provision = mock(HostProvisionService.class);
        users = mock(UserRepository.class);
        lifecycle = mock(HostLifecycleService.class);
        agents = mock(AgentRepository.class);
        attachments = mock(AttachmentService.class);
        confirmations = new PlatformOperationConfirmationManager(mock(AuditLogService.class));
        tool = new HostManageTool(provision, users).forUser(1L, "127.0.0.1");
        ReflectionTestUtils.setField(tool, "gate", new PlatformOperationGate(confirmations));
        ReflectionTestUtils.setField(tool, "attachments", attachments);
        ReflectionTestUtils.setField(tool, "hostLifecycle", lifecycle);
        ReflectionTestUtils.setField(tool, "agentRepository", agents);
        ReflectionTestUtils.setField(tool, "filter", new SensitiveDataFilter());
        User active = new User();
        active.setStatus(1);
        active.setUsername("operator");
        when(users.findById(1L)).thenReturn(Optional.of(active));
    }

    private static OrchestrationRun run(LinkedBlockingQueue<AgentEvent> events) {
        OrchestrationRun run = new OrchestrationRun();
        run.bindSession("session", events::add);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        return run;
    }

    private static String operationId(AgentEvent event) {
        return String.valueOf(event.getPlatformOperationData().get("operationId"));
    }

    @Test
    void passwordHostIsCreatedOnlyAfterConfirmationAndNeverExposesThePassword() throws Exception {
        setUp();
        when(provision.saveAndMaybeDeploy(any())).thenReturn(HostCredentialVO.builder().id(3L).ip("10.0.0.5")
                .sshPort(22).latestAttemptId("attempt-3").provisionStatus("QUEUED").build());
        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() ->
                    tool.addHost("10.0.0.5", 22, "root", "super-secret", null, "demo")));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card).isNotNull();
            assertThat(card.getPlatformOperationData())
                    .containsEntry("action", "ADD_HOST")
                    .containsEntry("authType", "password")
                    .containsEntry("target", "root@10.0.0.5:22");
            assertThat(card.getPlatformOperationData().toString()).doesNotContain("super-secret");

            assertThat(confirmations.decide(operationId(card), "session", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("已提交主机部署任务");

            ArgumentCaptor<HostProvisionRequest> request = ArgumentCaptor.forClass(HostProvisionRequest.class);
            verify(provision).saveAndMaybeDeploy(request.capture());
            assertThat(request.getValue().getAuthType()).isEqualTo("password");
            assertThat(request.getValue().getSshPassword()).isEqualTo("super-secret");
            assertThat(request.getValue().getSshPrivateKey()).isNull();
            assertThat(request.getValue().getDeployNow()).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void uploadedPrivateKeyIsUsedServerSideAndClearedWithoutEnteringTheCard() throws Exception {
        setUp();
        var sshKey = new AttachmentService.SshKey("id_rsa", PRIVATE_KEY);
        when(attachments.readSshPrivateKey("attachment-1", "session", 1L)).thenReturn(sshKey);
        when(provision.saveAndMaybeDeploy(any())).thenReturn(HostCredentialVO.builder().id(4L).ip("10.0.0.6")
                .sshPort(22).provisionStatus("SAVED").build());
        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() ->
                    tool.addHost("10.0.0.6", 22, "root", null, "attachment-1", null)));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card).isNotNull();
            assertThat(card.getPlatformOperationData())
                    .containsEntry("action", "ADD_HOST")
                    .containsEntry("authType", "key")
                    .containsEntry("attachmentName", "id_rsa")
                    .containsEntry("attachmentId", "attachment-1");
            assertThat(card.getPlatformOperationData().toString()).doesNotContain("secret-material");

            assertThat(confirmations.decide(operationId(card), "session", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("SSH 私钥");

            ArgumentCaptor<HostProvisionRequest> request = ArgumentCaptor.forClass(HostProvisionRequest.class);
            verify(provision).saveAndMaybeDeploy(request.capture());
            assertThat(request.getValue().getAuthType()).isEqualTo("key");
            assertThat(request.getValue().getSshPrivateKey()).isEqualTo(PRIVATE_KEY);
            assertThat(request.getValue().getSshPassword()).isNull();
            verify(attachments).consumeSshPrivateKey("attachment-1", 1L);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void hostRemovalNeedsConfirmationAndRejectNeverDeletes() throws Exception {
        setUp();
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        agent.setIp("10.0.0.7");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        when(lifecycle.removeHost("a", 1L, "AI")).thenReturn(agent);

        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> tool.requestRemoveHost("a")));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card.getPlatformOperationData())
                    .containsEntry("action", "REMOVE_HOST")
                    .containsEntry("target", "demo (10.0.0.7)");
            assertThat(confirmations.decide(operationId(card), "session", 1L, false, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("不会执行");
            verify(lifecycle, never()).removeHost(anyString(), anyLong(), anyString());

            Future<String> confirmed = executor.submit(() -> run.call(() -> tool.requestRemoveHost("a")));
            AgentEvent second = events.poll(5, TimeUnit.SECONDS);
            assertThat(confirmations.decide(operationId(second), "session", 1L, true, "127.0.0.1")).isTrue();
            assertThat(confirmed.get(5, TimeUnit.SECONDS)).contains("已从平台移除主机");
            verify(lifecycle).removeHost("a", 1L, "AI");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void onlyTheUninstallTicketProvesQueueAdmissionAndNeverCompletion() {
        setUp();
        var uninstall = mock(HostUninstallService.class);
        ReflectionTestUtils.setField(tool, "hostUninstall", uninstall);
        Agent agent = new Agent();
        agent.setId("a");
        agent.setHostname("demo");
        agent.setIp("192.0.2.1");
        when(agents.findById("a")).thenReturn(Optional.of(agent));
        when(uninstall.info("a")).thenReturn(new HostUninstallService.Info(true, null));
        when(uninstall.requestUninstall("a", 1L, "AI", false))
                .thenReturn(new HostUninstallService.UninstallTicket("attempt-1", 4L))
                .thenThrow(new IllegalStateException("SUCCEEDED"));
        var context = new AiToolContext(1L, "ip", "session", new AiToolContext.Global());
        for (var status : List.of(ToolOutcome.Status.ACCEPTED, ToolOutcome.Status.UNKNOWN)) {
            var run = new OrchestrationRun();
            run.bindExecutionMode(ChatExecutionMode.BUILD);
            run.bindSession("session", event -> assertThat(confirmations.decide(
                    operationId(event), "session", 1L, true, "ip")).isTrue());
            var captured = run.call(() -> ServerToolInvocation.capture(run.newToolInvocationId(), context,
                    "requestRemoveHost", () -> tool.requestRemoveHost("a", true)));
            assertThat(captured.admitted()).isTrue();
            assertThat(captured.outcome().status()).isEqualTo(status);
        }
        verify(uninstall, times(2)).requestUninstall("a", 1L, "AI", false);
    }

    @Test
    void takeoverNeedsConfirmationAndQueuesWithMatchingIp() throws Exception {
        setUp();
        when(provision.getById(9L)).thenReturn(HostCredentialVO.builder().id(9L).ip("10.0.0.9")
                .sshPort(22).sshUsername("root").provisionStatus("EXISTING_INSTALLATION").build());
        when(provision.takeover(9L, "10.0.0.9")).thenReturn(HostCredentialVO.builder().id(9L)
                .ip("10.0.0.9").sshPort(22).sshUsername("root").provisionStatus("QUEUED").build());
        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(events);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> result = executor.submit(() -> run.call(() -> tool.takeoverHost(9L, "10.0.0.9")));
            AgentEvent card = events.poll(5, TimeUnit.SECONDS);
            assertThat(card).isNotNull();
            assertThat(card.getPlatformOperationData())
                    .containsEntry("action", "TAKEOVER_HOST")
                    .containsEntry("credentialId", 9L)
                    .containsEntry("target", "root@10.0.0.9:22");
            assertThat(confirmations.decide(operationId(card), "session", 1L, true, "127.0.0.1")).isTrue();
            assertThat(result.get(5, TimeUnit.SECONDS)).contains("已提交接管任务");
            verify(provision).takeover(9L, "10.0.0.9");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void takeoverRejectsMismatchedIpBeforeShowingACard() {
        setUp();
        when(provision.getById(9L)).thenReturn(HostCredentialVO.builder().id(9L).ip("10.0.0.9")
                .sshPort(22).sshUsername("root").build());
        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = run(events);
        assertThat(run.call(() -> tool.takeoverHost(9L, "10.0.0.10"))).contains("确认 IP 与部署记录不一致");
        assertThat(events).isEmpty();
        verify(provision, never()).takeover(anyLong(), anyString());
    }

    @Test
    void planModeCannotRequestHostMutations() {
        setUp();
        var events = new LinkedBlockingQueue<AgentEvent>();
        OrchestrationRun run = new OrchestrationRun();
        run.bindSession("session", events::add);
        run.bindExecutionMode(ChatExecutionMode.PLAN);
        assertThat(run.call(() -> tool.addHost("10.0.0.5", 22, "root", "p", null, null))).contains("Plan 模式");
        assertThat(run.call(() -> tool.requestRemoveHost("a"))).contains("Plan 模式");
        verifyNoInteractions(provision, lifecycle, agents, attachments);
    }
}
