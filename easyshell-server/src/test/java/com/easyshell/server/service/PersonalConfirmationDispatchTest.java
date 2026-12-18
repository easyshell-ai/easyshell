package com.easyshell.server.service;

import com.easyshell.server.ai.service.AiChatContinuationService.RiskDecision;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.impl.TaskServiceImpl;
import com.easyshell.server.service.impl.TaskCounterService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real confirmation -> unique gate -> task/job/snapshot -> afterCommit send. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({DispatchConfirmationService.class, DispatchConfirmationFailureAudit.class, TaskServiceImpl.class, TaskCounterService.class,
        TaskTargetSnapshotRepository.class, PersonalConfirmationDispatchTest.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PersonalConfirmationDispatchTest extends MigratedH2TestSupport {
    @TestConfiguration static class Config {
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean DispatchConfirmationHmac signatures() {
            return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
        }
        @Bean DispatchEvidenceVerifier legacyWorkflowVerifier() {
            return new DispatchEvidenceVerifier() {
                public DispatchAuthority supports() { return DispatchAuthority.HUMAN_APPROVED; }
                public String verify(String ref, String script, Long actor) { return null; }
            };
        }
    }
    @Autowired TaskService service;
    @Autowired TaskRepository tasks;
    @Autowired JobRepository jobs;
    @Autowired AgentRepository agents;
    @Autowired DispatchConfirmationRepository confirmations;
    @MockitoBean ScriptAccess scripts;
    @MockitoBean HostIdentityService identities;
    @MockitoBean HostAclService hosts;
    @MockitoBean ClusterService clusters;
    @MockitoBean TagService tags;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean SensitiveDataFilter filter;
    @MockitoBean LiteUserAccess users;
    @MockitoBean AuditLogService audit;
    @MockitoBean AgentWebSocketHandler agentSocket;
    @MockitoBean TaskLogWebSocketHandler taskSocket;
    @MockitoBean com.easyshell.server.security.UserSessionAccess userSessions;
    @MockitoBean AgentConnectionFence connectionFence;
    @MockitoBean JobSendLedger sendLedger;
    @MockitoBean com.easyshell.server.security.JwtUtils jwtUtils;
    @MockitoBean com.easyshell.server.security.AgentCredentialGenerationValidator credentialGenerations;
    @MockitoBean com.easyshell.server.ai.service.AiChatContinuationService continuations;
    @MockitoBean com.easyshell.server.ai.service.ContinuationResumer continuationResumer;
    private final CompletableFuture<Job> sent = new CompletableFuture<>();

    @BeforeEach void setup() {
        var user = new User(); user.setId(42L); user.setUsername("alice");
        when(users.requireActive(42L)).thenReturn(user);
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        when(filter.filter(anyString())).thenAnswer(i -> i.getArgument(0));
        when(identities.lock("personal-host")).thenReturn(new HostIdentityService.Identity("personal-host", 2L, true));
        when(hosts.isActiveGeneration(42L, "personal-host", 2L)).thenReturn(true);
        when(agentSocket.dispatchJobDetailed(eq("personal-host"), any(), anyString(), anyInt(), eq(2L), eq(false)))
                .thenAnswer(call -> {
                    sent.complete(call.getArgument(1));
                    return AgentWebSocketHandler.DispatchResult.sent();
                });
        Agent agent = new Agent(); agent.setId("personal-host"); agent.setHostname("personal-host");
        agent.setIp("127.0.0.1"); agent.setStatus(1); agents.saveAndFlush(agent);
    }
    private com.easyshell.server.model.entity.Task submit() {
        var r = new TaskCreateRequest(); r.setName("dangerous task"); r.setScriptContent("systemctl restart example");
        r.setScriptType("bash"); r.setAgentIds(List.of("personal-host")); r.setTimeoutSeconds(60);
        return service.submitForConfirmation(r, 42L, "manual", null);
    }
    private void assertSingleDispatch(String taskId) throws Exception {
        // The commit enqueues a worker; it does not wait for the socket call.
        var job = sent.get(3, TimeUnit.SECONDS);
        assertThat(job.getTaskId()).isEqualTo(taskId);
        assertThat(jobs.findByTaskId(taskId)).extracting(Job::getId).containsExactly(job.getId());
        verify(agentSocket).dispatchJobDetailed(eq("personal-host"), any(), eq("systemctl restart example"),
                eq(60), eq(2L), eq(false));
    }

    @Test void suspendedRiskConfirmationMarksTheContinuationReadyAfterDispatch() throws Exception {
        var pending = submit();
        when(continuations.markRiskReady(eq(pending.getId()), anyString(), eq(42L), eq(RiskDecision.ONCE)))
                .thenReturn(new com.easyshell.server.ai.service.AiChatContinuationService.Ready(
                        "continuation-1", "RISK_CONFIRMATION"));

        var actual = service.confirmExecution(pending.getId(), 42L);

        assertSingleDispatch(actual.getId());
        verify(continuations).markRiskReady(eq(pending.getId()), contains("DISPATCHED"), eq(42L), eq(RiskDecision.ONCE));
        verify(continuationResumer).tryResume("continuation-1");
    }

    @Test void suspendedRiskRejectionMarksTheContinuationReadyAfterCommit() {
        var pending = submit();
        when(continuations.markRiskReady(eq(pending.getId()), anyString(), eq(42L), eq(RiskDecision.REJECTED)))
                .thenReturn(new com.easyshell.server.ai.service.AiChatContinuationService.Ready(
                        "continuation-1", "RISK_CONFIRMATION"));

        service.rejectExecution(pending.getId(), 42L);

        verify(continuations).markRiskReady(eq(pending.getId()), contains("REJECTED"), eq(42L), eq(RiskDecision.REJECTED));
        verify(continuationResumer).tryResume("continuation-1");
    }

    @Test void confirmedBashCreatesOneRealTaskAndJobsAndRejectsReplay() throws Exception {
        var pending = submit();
        var actual = service.confirmExecution(pending.getId(), 42L);
        assertThat(actual.getScriptType()).isEqualTo("bash");
        var c = confirmations.findByPendingTaskId(pending.getId()).orElseThrow();
        assertThat(c.getDispatchedTaskId()).isEqualTo(actual.getId()); assertThat(c.getConsumedAt()).isNotNull();
        assertThat(service.getTaskDetail(pending.getId()).getConfirmation().status()).isEqualTo("confirmed");
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(), 42L))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertSingleDispatch(actual.getId());
    }
    @Test void auditFailureRollsBackRealTaskJobsAndEvidenceBeforeAnySend() {
        var pending = submit(); long count = tasks.count(); long jobCount = jobs.count();
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(eq(42L), eq("alice"),
                eq("DISPATCH_CONFIRMATION_APPROVE"), anyString(), anyString(), anyString(), isNull(), eq("success"));
        assertThatThrownBy(() -> service.confirmExecution(pending.getId(), 42L)).isInstanceOf(IllegalStateException.class);
        assertThat(tasks.count()).isEqualTo(count); assertThat(jobs.count()).isEqualTo(jobCount);
        var c = confirmations.findByPendingTaskId(pending.getId()).orElseThrow();
        assertThat(c.getStatus()).isEqualTo("pending"); assertThat(c.getConsumedAt()).isNull();
        verify(agentSocket, never()).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
    }

    @Test void offlineConfirmationReturnsPersistedTerminalTaskStatus() {
        var pending = submit();
        var agent = agents.findById("personal-host").orElseThrow(); agent.setStatus(0); agents.saveAndFlush(agent);
        when(agentSocket.isAgentConnected("personal-host")).thenReturn(false);
        var actual = service.confirmExecution(pending.getId(), 42L);
        var persisted = tasks.findById(actual.getId()).orElseThrow();
        assertThat(actual.getStatus()).isEqualTo(persisted.getStatus());
        assertThat(actual.getFailedCount()).isEqualTo(1);
        assertThat(persisted.getFailedCount()).isEqualTo(1);
        assertThat(jobs.findByTaskId(actual.getId())).extracting(Job::getStatus).containsExactly(3);
        verify(agentSocket, never()).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
        assertThat(service.getTaskDetail(pending.getId()).getConfirmation().status()).isEqualTo("confirmed");
    }
}
