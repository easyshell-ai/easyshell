package com.easyshell.server.service;

import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ScheduledExecutionBinding;
import com.easyshell.server.ai.service.ScheduledScriptIntent;
import com.easyshell.server.ai.service.ScheduledScriptTargets;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.*;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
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
@Import({DispatchConfirmationService.class, DispatchConfirmationFailureAudit.class, DispatchConfirmationIntegrationTest.Config.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DispatchConfirmationIntegrationTest extends MigratedH2TestSupport {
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
    @MockitoSpyBean DispatchConfirmationHmac signatures;
    @Autowired JdbcTemplate jdbc;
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

    @Test void signerOutageDiscardsPartialSummariesWithoutRollingBackTheJoinedSnapshot() {
        assertThat(AopUtils.isAopProxy(service)).isTrue();
        var first = submit().getId();
        var second = submit().getId();
        var unavailable = new DispatchConfirmationHmac("invalid");
        doCallRealMethod().doAnswer(call -> unavailable.valid(call.getArgument(0)))
                .when(signatures).valid(any(DispatchConfirmation.class));

        var snapshot = new TransactionTemplate(transactionManager);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        snapshot.executeWithoutResult(status -> {
            assertThat(service.summaries(List.of(first, second))).isEmpty();
            assertThat(status.isRollbackOnly()).isFalse();
            assertThat(tasks.findById(first)).isPresent();
        });
        verify(signatures, times(2)).valid(any(DispatchConfirmation.class));
        assertThatThrownBy(() -> service.summary(second)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(503));
        verifyNoInteractions(dispatcher);
    }

    @Test void summaryReadsScaleByDistinctRequestedIdsAndUseOneSelectForScalar() {
        var ids = new ArrayList<String>();
        var rows = new ArrayList<Object[]>();
        var c = evidence(submit());
        for (int i = 0; i < 601; i++) {
            c.setId(UUID.randomUUID().toString());
            c.setPendingTaskId("batch-" + i);
            ids.add(c.getPendingTaskId());
            rows.add(new Object[]{c.getId(), c.getPendingTaskId(), c.getSubmittedBy(), c.getSubmittedUsername(),
                    c.getSource(), c.getScriptType(), c.getFinalScript(), c.getTargetsJson(), c.getScriptPreview(),
                    c.getTimeoutSeconds(), signatures.sign(c), c.getRiskLevel(), c.getStatus(), c.getCreatedAt(),
                    c.getExpiresAt(), c.getSignatureVersion(), c.getProvenanceJson()});
        }
        jdbc.batchUpdate("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,
                    expires_at,signature_version,provenance_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, rows);
        var counter = new HostBatchReadCount(jdbc);
        try {
            assertThat(service.summaries(Arrays.asList(null, "", "  "))).isEmpty();
            assertThat(counter.reads()).isZero();
            var single = service.summary(ids.get(0));
            assertThat(counter.reads()).isOne();
            for (int size : List.of(1, 100, 500, 501)) {
                var requested = new ArrayList<>(ids.subList(0, size));
                requested.add(ids.get(0));
                var summaries = service.summaries(requested);
                assertThat(counter.reads()).as("distinct ids: %d", size).isEqualTo(size > 500 ? 2 : 1);
                assertThat(summaries).hasSize(size).containsEntry(ids.get(0), single);
                assertThat(summaries.values()).allSatisfy(view -> assertThat(view.confirmable()).isTrue());
            }
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
    }

    @Test void signedScheduledAndExpiredEvidenceSurvivesMalformedAndTamperedNeighbors() throws Exception {
        var good = submit().getId();
        var scheduled = submit().getId();
        var legacy = submit().getId();
        var expired = submit().getId();
        var tampered = submit().getId();
        var malformed = submit().getId();
        var nullTarget = submit().getId();
        var duplicate = submit().getId();
        var target = new TaskTargetSnapshot.Target("host", 7);
        var mapper = new ObjectMapper();
        var scope = new ScheduledExecutionBinding.Scope("occ", 7, "slot", 100,
                new ScheduledScriptIntent(42L, 1, false, "digest", "shell", 60),
                new ScheduledScriptTargets.Snapshot("agent", List.of("host"), List.of(target), List.of(), "fingerprint"));
        String scopeJson = mapper.writeValueAsString(scope);
        String duplicateJson = mapper.writeValueAsString(List.of(target, target));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            for (var id : List.of(scheduled, legacy, expired, malformed, nullTarget, duplicate)) {
                var c = confirmations.lockByPendingTaskId(id).orElseThrow();
                if (id.equals(scheduled) || id.equals(legacy)) c.setSource(ScheduledExecutionBinding.SOURCE);
                if (id.equals(scheduled)) c.setTargetsJson(scopeJson);
                if (id.equals(expired)) c.setExpiresAt(c.getCreatedAt().minusMinutes(1));
                if (id.equals(malformed)) c.setTargetsJson("{invalid");
                if (id.equals(nullTarget)) c.setTargetsJson("[null]");
                if (id.equals(duplicate)) c.setTargetsJson(duplicateJson);
                c.setIntentHmac(signatures.sign(c));
            }
            confirmations.lockByPendingTaskId(tampered).orElseThrow().setScriptPreview("forged preview");
        });
        var summaries = service.summaries(List.of(malformed, scheduled, tampered, expired, nullTarget, legacy,
                duplicate, "missing", good));
        assertThat(summaries).containsOnlyKeys(good, scheduled, tampered, expired, legacy);
        summaries.forEach((id, view) -> assertThat(view).isEqualTo(service.summary(id)));
        assertThat(summaries.get(good).confirmable()).isTrue();
        assertThat(summaries.get(scheduled).targets()).containsExactly(target);
        assertThat(summaries.get(scheduled).confirmable()).isTrue();
        assertThat(summaries.get(legacy).confirmable()).isFalse();
        assertThat(summaries.get(expired).status()).isEqualTo("expired");
        assertThat(summaries.get(expired).confirmable()).isFalse();
        var invalid = summaries.get(tampered);
        assertThat(invalid.status()).isEqualTo("invalid");
        assertThat(invalid.confirmable()).isFalse();
        assertThat(invalid.submittedBy()).isNull();
        assertThat(invalid.targets()).isNull();
        assertThat(invalid.timeoutSeconds()).isNull();
        assertThat(invalid.scriptPreview()).isNull();
        assertThatThrownBy(() -> service.summary(malformed)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dispatcher);
    }

    @Test void duplicateRowsAndDatabaseCollationAliasesCannotSupplyAnotherTasksSummary() {
        var repository = mock(DispatchConfirmationRepository.class);
        var scoped = new DispatchConfirmationService(repository, tasks, snapshots, scripts, identities, hosts,
                clusters, tags, risks, filter, users, audit, new ObjectMapper(), dispatcher, signatures, null, null);
        var duplicate = evidence(submit());
        var other = evidence(submit());
        var exact = evidence(submit());
        var alias = other.getPendingTaskId().toUpperCase(Locale.ROOT);
        when(repository.findByPendingTaskIdIn(anyCollection())).thenReturn(List.of(duplicate, other, exact, duplicate));
        when(repository.findByPendingTaskId(alias)).thenReturn(Optional.of(other));
        assertThat(scoped.summaries(List.of(alias, duplicate.getPendingTaskId(), exact.getPendingTaskId())))
                .containsOnlyKeys(exact.getPendingTaskId());
        assertThat(scoped.summary(alias)).isNull();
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
        var consumed = service.summaries(List.of(pending.getId())).get(pending.getId());
        assertThat(consumed.status()).isEqualTo("confirmed");
        assertThat(consumed.dispatchedTaskId()).isEqualTo(executed.getId());
        assertThat(consumed.confirmable()).isFalse();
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
        var batch = service.summaries(List.of(pending.getId()));
        assertThat(batch).containsEntry(pending.getId(), summary);
        assertThat(new ObjectMapper().findAndRegisterModules().writeValueAsString(batch))
                .doesNotContain("PRIVATE_VALUE", "intentHmac", "finalScript", "provenanceJson", evidence(pending).getIntentHmac());
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(pending.getId()).orElseThrow(); c.setScriptPreview("forged preview");
        });
        assertThat(service.summary(pending.getId()).scriptPreview()).isNull();
        assertThat(service.summary(pending.getId()).confirmable()).isFalse();
    }
}
