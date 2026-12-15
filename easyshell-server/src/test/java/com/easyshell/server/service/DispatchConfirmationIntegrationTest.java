package com.easyshell.server.service;

import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:personal_confirmation;DB_CLOSE_DELAY=-1;MODE=MySQL")
@Import({DispatchConfirmationService.class, DispatchConfirmationFailureAudit.class, DispatchConfirmationIntegrationTest.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DispatchConfirmationIntegrationTest {
    @org.springframework.data.jpa.repository.config.EnableJpaAuditing
    @TestConfiguration static class Config {
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean DispatchConfirmationHmac signatures() {
            return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
        }
    }
    @Autowired DispatchConfirmationService service;
    @Autowired DispatchConfirmationRepository confirmations;
    @Autowired TaskRepository tasks;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired DispatchConfirmationHmac signatures;
    @MockitoBean TaskService dispatcher;
    @MockitoBean TaskTargetSnapshotRepository snapshots;
    @MockitoBean ScriptAccess scripts;
    @MockitoBean HostIdentityService identities;
    @MockitoBean HostAclService hosts;
    @MockitoBean ClusterService clusters;
    @MockitoBean TagService tags;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean SensitiveDataFilter filter;
    @MockitoBean LiteUserAccess users;
    @MockitoBean AuditLogService audit;

    @BeforeEach void setup() {
        User user = new User(); user.setId(42L); user.setUsername("alice");
        when(users.requireActive(42L)).thenReturn(user);
        User other = new User(); other.setId(99L); other.setUsername("bob");
        when(users.requireActive(99L)).thenReturn(other);
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 7, true));
        when(hosts.isActiveGeneration(42L, "host", 7)).thenReturn(true);
        when(filter.filter(anyString())).thenAnswer(i -> i.getArgument(0));
    }
    Task submit() {
        TaskCreateRequest r = new TaskCreateRequest(); r.setName("confirm test");
        r.setScriptContent("echo {{A}}"); r.setParameters(Map.of("A", "{{B}}", "B", "replaced twice"));
        r.setAgentIds(List.of("host")); r.setTimeoutSeconds(60);
        return service.submit(r, 42L, "manual", null);
    }
    DispatchConfirmation evidence(Task pending) {
        return new TransactionTemplate(transactionManager).execute(tx -> confirmations.lockByPendingTaskId(pending.getId()).orElseThrow());
    }
    @Test void freezesOnceAndConsumesWithActualTaskInOneTransaction() {
        Task pending = submit();
        assertThat(pending.getScriptContent()).isEqualTo("echo {{B}}");
        var c = evidence(pending);
        assertThat(c.getTargetsJson()).contains("\"generation\":7");
        var preview = service.summary(pending.getId());
        assertThat(preview.submittedBy()).isEqualTo(42L);
        assertThat(preview.targets()).containsExactly(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 7));
        assertThat(preview.timeoutSeconds()).isEqualTo(60);
        assertThat(preview.scriptPreview()).isEqualTo(c.getScriptPreview());
        assertThat(preview.confirmable()).isTrue();
        when(dispatcher.createAndDispatch(any(), eq(42L), eq(DispatchAuthority.HUMAN_APPROVED), anyString()))
                .thenAnswer(inv -> {
                    TaskCreateRequest request = inv.getArgument(0);
                    assertThat(request.getParameters()).isNull();
                    assertThat(request.getScriptContent()).isEqualTo(preview.scriptPreview());
                    assertThat(request.getAgentIds()).containsExactlyElementsOf(preview.targets().stream()
                            .map(com.easyshell.server.model.dto.TaskTargetSnapshot.Target::agentId).toList());
                    assertThat(request.getTimeoutSeconds()).isEqualTo(preview.timeoutSeconds());
                    String ref = inv.getArgument(3);
                    var prepared = service.prepare(ref, 42L);
                    Task actual = new Task(); actual.setId("task_actual_" + UUID.randomUUID());
                    actual.setName("actual"); actual.setCreatedBy(42L);
                    var targets = List.of(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 7));
                    assertThat(service.verifyAndConsume(prepared, ref, new DispatchEvidenceVerifier.DispatchContext(
                            request.getScriptContent(), 42L, targets, 60, actual.getId()))).isEqualTo(ref);
                    tasks.saveAndFlush(actual);
                    return actual;
                });
        Task executed = service.confirm(pending.getId(), 42L);
        assertThat(evidence(pending).getDispatchedTaskId()).isEqualTo(executed.getId());
        assertThat(evidence(pending).getConsumedAt()).isNotNull();
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
    }
    @Test void rejectsOtherActorAndMissingLegacyEvidence() {
        Task pending = submit();
        assertThatThrownBy(() -> service.confirm(pending.getId(), 99L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.confirm("legacy_task_without_binding", 42L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dispatcher);
        assertThat(evidence(pending).getStatus()).isEqualTo("pending");
        verify(audit).logSync(eq(99L), eq("bob"), eq("DISPATCH_CONFIRMATION_APPROVE"), eq("task"),
                eq(pending.getId()), eq("reasonCode=403"), isNull(), eq("failure"));
    }
    @Test void auditFailureRollsBackDecisionAndConsumption() {
        Task pending = submit();
        when(dispatcher.createAndDispatch(any(), eq(42L), any(), anyString())).thenAnswer(inv -> {
            String ref = inv.getArgument(3);
            var p = service.prepare(ref, 42L);
            service.verifyAndConsume(p, ref, new DispatchEvidenceVerifier.DispatchContext("echo {{B}}", 42L,
                    List.of(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 7)), 60, "rolled_back"));
            Task task = new Task(); task.setId("rolled_back"); task.setName("rolled back"); tasks.saveAndFlush(task);
            return task;
        });
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(eq(42L), eq("alice"),
                eq("DISPATCH_CONFIRMATION_APPROVE"), anyString(), anyString(), anyString(), isNull(), anyString());
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(IllegalStateException.class);
        assertThat(evidence(pending).getStatus()).isEqualTo("pending");
        assertThat(evidence(pending).getConsumedAt()).isNull();
        assertThat(tasks.findById("rolled_back")).isEmpty();
    }
    @Test void expirationIsDurableAndNeverDispatches() {
        Task pending = submit();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow();
            c.setExpiresAt(LocalDateTime.now().minusMinutes(1)); c.setIntentHmac(signatures.sign(c));
        });
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        service.expirePending();
        assertThat(evidence(pending).getStatus()).isEqualTo("expired");
        assertThat(tasks.findById(pending.getId()).orElseThrow().getApprovalStatus()).isEqualTo("expired");
        verifyNoInteractions(dispatcher);
    }

    @Test void concurrentConfirmationProducesOneDispatch() throws Exception {
        Task pending = submit();
        when(dispatcher.createAndDispatch(any(), eq(42L), any(), anyString())).thenAnswer(inv -> {
            Task actual = new Task(); actual.setId("concurrent_actual"); actual.setName("concurrent actual");
            return tasks.saveAndFlush(actual);
        });
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Boolean> call = () -> {
                start.await();
                try { service.confirm(pending.getId(), 42L); return true; }
                catch (BusinessException e) { return false; }
            };
            var first = pool.submit(call); var second = pool.submit(call); start.countDown();
            assertThat(List.of(first.get(10, java.util.concurrent.TimeUnit.SECONDS),
                    second.get(10, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            verify(dispatcher, times(1)).createAndDispatch(any(), eq(42L), any(), anyString());
        } finally { pool.shutdownNow(); }
    }

    @Test void bashTypeIsFrozenAndChangedInterpreterOrGenerationCannotConsume() {
        TaskCreateRequest request = new TaskCreateRequest(); request.setName("bash confirmation");
        request.setScriptId(101L); request.setAgentIds(List.of("host")); request.setTimeoutSeconds(60);
        Script script = new Script(); script.setContent("systemctl restart example"); script.setScriptType("bash");
        when(scripts.requireRead(42L, 101L)).thenReturn(script);
        Task pending = service.submit(request, 42L, "manual", null);
        assertThat(evidence(pending).getScriptType()).isEqualTo("bash");
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow();
            c.setStatus("approved"); c.setDecidedBy(42L); c.setDecidedAt(LocalDateTime.now());
        });
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            String ref = "dispatch_confirmation:" + evidence(pending).getId();
            var prepared = service.prepare(ref, 42L);
            var target = new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 7);
            assertThat(service.verifyAndConsume(prepared, ref, new DispatchEvidenceVerifier.DispatchContext(
                    script.getContent(), 42L, List.of(target), 60, "wrong_type", "shell"))).isNull();
            assertThat(service.verifyAndConsume(prepared, ref, new DispatchEvidenceVerifier.DispatchContext(
                    script.getContent(), 42L, List.of(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 8)),
                    60, "wrong_generation", "bash"))).isNull();
            assertThat(service.verifyAndConsume(prepared, ref, new DispatchEvidenceVerifier.DispatchContext(
                    script.getContent(), 42L, List.of(target), 60, "bash_actual", "bash"))).isEqualTo(ref);
        });
        assertThat(service.summary(pending.getId()).status()).isEqualTo("confirmed");
        assertThat(service.summary(pending.getId()).dispatchedTaskId()).isEqualTo("bash_actual");
    }

    @Test void tamperedIntentCannotBeConfirmedAndRejectionIsDurable() {
        Task pending = submit();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow();
            c.setTimeoutSeconds(99);
        });
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        Task other = submit();
        service.reject(other.getId(), 42L);
        assertThat(evidence(other).getStatus()).isEqualTo("rejected");
        assertThatThrownBy(() -> service.confirm(other.getId(), 42L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dispatcher);
    }

    @Test void signatureSurvivesDatabaseDeadlinePrecisionAndProtectsEveryImmutableField() {
        Task pending = submit();
        var c = evidence(pending);
        assertThat(c.getCreatedAt().getNano() % 1000).isZero();
        assertThat(c.getExpiresAt()).isEqualTo(c.getCreatedAt().plusMinutes(15));
        assertThat(signatures.valid(c)).isTrue();
        String username = c.getSubmittedUsername(); c.setSubmittedUsername("other");
        assertThat(signatures.valid(c)).isFalse(); c.setSubmittedUsername(username);
        var deadline = c.getExpiresAt(); c.setExpiresAt(deadline.plusSeconds(1));
        assertThat(signatures.valid(c)).isFalse(); c.setExpiresAt(deadline);
        c.setScriptPreview("changed preview"); assertThat(signatures.valid(c)).isFalse();
        c.setExpiresAt(null); assertThat(signatures.valid(c)).isFalse();
    }

    @Test void malformedReferencesAndInvalidSummaryNeverOfferConfirmation() {
        assertThat(service.acceptsEvidence("dispatch_confirmation:" + "-".repeat(36))).isFalse();
        Task pending = submit();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow();
            c.setFinalScript("changed script");
        });
        var summary = service.summary(pending.getId());
        assertThat(summary.status()).isEqualTo("invalid"); assertThat(summary.confirmable()).isFalse();
        assertThat(summary.submittedBy()).isNull(); assertThat(summary.targets()).isNull();
        assertThat(summary.timeoutSeconds()).isNull(); assertThat(summary.scriptPreview()).isNull();
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.confirm(pending.getId(), 42L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dispatcher);
    }

    @Test void summarySerializesOnlySignedRedactedPreviewAndNeverSignatureOrFinalScript() throws Exception {
        when(filter.filter("echo PRIVATE_VALUE")).thenReturn("echo [REDACTED]");
        var request = new TaskCreateRequest(); request.setName("preview"); request.setScriptContent("echo PRIVATE_VALUE");
        request.setAgentIds(List.of("host")); request.setTimeoutSeconds(45);
        assertThatThrownBy(() -> service.submit(request, 42L, "scheduled", null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("occurrence");
        var pending = service.submit(request, 42L, "manual", null);
        var summary = service.summary(pending.getId());
        assertThat(summary.scriptPreview()).isEqualTo("echo [REDACTED]");
        assertThat(summary.targets()).containsExactly(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("host", 7));
        assertThat(summary.timeoutSeconds()).isEqualTo(45);
        var tree = new ObjectMapper().findAndRegisterModules().valueToTree(summary);
        String json = tree.toString();
        assertThat(json).doesNotContain("PRIVATE_VALUE", "intentHmac", "finalScript", evidence(pending).getIntentHmac());
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow(); c.setScriptPreview("forged preview");
        });
        assertThat(service.summary(pending.getId()).scriptPreview()).isNull();
        assertThat(service.summary(pending.getId()).confirmable()).isFalse();
    }
}
