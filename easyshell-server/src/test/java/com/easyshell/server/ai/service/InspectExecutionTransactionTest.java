package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.*;
import com.easyshell.server.service.impl.TaskCounterService;
import com.easyshell.server.service.impl.TaskServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real risk gate, signed decision, job snapshots, wave reservations and report binding. No live transport. */
@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ContextConfiguration(classes = ScheduledExecutionTestConfig.class)
@Import({InspectExecutionService.class, ScheduledExecutionBinding.class, AiScheduleOccurrenceService.class,
        ScheduledApprovalReconciler.class, ScheduledConfirmationTracker.class, ScheduledScriptClaims.class,
        ScheduledScriptTargets.class, ScheduledDispatchWaves.class, TaskDispatchQueue.class, TaskTrafficBudget.class,
        DispatchConfirmationService.class, DispatchConfirmationFailureAudit.class, TaskServiceImpl.class,
        TaskCounterService.class, TaskTargetSnapshotRepository.class, HostIdentityService.class,
        HostAclService.class, LiteUserAccess.class})
class InspectExecutionTransactionTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.jpa.properties.hibernate.hbm2ddl.auto", () -> "none");
    }

    @Autowired InspectExecutionService service;
    @Autowired DispatchConfirmationService decisions;
    @Autowired DispatchConfirmationRepository confirmations;
    @Autowired DispatchConfirmationHmac signatures;
    @Autowired TaskService tasks;
    @Autowired TaskRepository taskRows;
    @Autowired UserRepository users;
    @Autowired AiScheduledTaskRepository schedules;
    @Autowired AiScheduleOccurrenceService occurrences;
    @Autowired ScheduledConfirmationTracker tracker;
    @Autowired ScheduledScriptClaims claims;
    @Autowired ScheduledScriptTargets targets;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoSpyBean AiInspectReportRepository reports;
    @MockitoBean ScriptAccess scripts;
    @MockitoBean ClusterService clusters;
    @MockitoBean TagService tags;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean SensitiveDataFilter filter;
    @MockitoBean AuditLogService audit;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean TaskLogWebSocketHandler logs;
    @MockitoBean JobSendLedger ledger;

    private static final String SCRIPT = "echo fixture";
    private final String host = "host-" + UUID.randomUUID();
    private long actor;
    private AiScheduledTask schedule;
    private String occurrence;

    @BeforeEach
    void setup() {
        // Snapshots are immutable. Give each case new owner/host keys and free previous test slots.
        jdbc.update("DELETE FROM ai_schedule_reservation");
        jdbc.update("""
                UPDATE ai_schedule_occurrence SET next_check_at=TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP(6))
                WHERE next_check_at IS NOT NULL
                """);
        actor = user();
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,?,1)", host, host, "192.0.2.1");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,7,1)", host);
        schedule = new AiScheduledTask();
        schedule.setName("s".repeat(128));
        schedule.setTaskType("custom");
        schedule.setCronExpression("0 0 1 * * *");
        schedule.setCreatedBy(actor);
        schedule.setTargetType("agent");
        schedule.setTargetIds(host);
        schedule.setScriptTemplate(SCRIPT);
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        when(filter.filter(SCRIPT)).thenReturn("redacted");
        when(socket.dispatchJobDetailed(eq(host), any(), eq(SCRIPT), eq(120), eq(7L), eq(false)))
                .thenReturn(AgentWebSocketHandler.DispatchResult.sent());
    }

    private long user() {
        var user = new User();
        user.setUsername(UUID.randomUUID().toString());
        user.setPassword("hash");
        return users.saveAndFlush(user).getId();
    }

    private String claim() throws Exception {
        schedule = schedules.saveAndFlush(schedule);
        boolean manual = !schedule.getEnabled();
        Instant now = Instant.now();
        String key = manual ? "manual:" + UUID.randomUUID() : "cron:" + now.getEpochSecond();
        var trigger = manual ? ScheduleTrigger.manual(actor) : ScheduleTrigger.TIMER;
        var slot = new AiScheduleOccurrenceService.ScriptSlot(schedule.getId(), key, now.getEpochSecond(), 1, trigger);
        var snapshot = targets.capture(schedule);
        assertThat(snapshot.complete()).isTrue();
        occurrence = occurrences.recordScript(slot, "CLAIMED", null,
                json.writeValueAsString(ScheduledScriptIntent.of(schedule, manual, SCRIPT).withSchedule(null, trigger)),
                json.writeValueAsString(snapshot), now);
        return occurrence;
    }

    @Test
    void twoWorkersAdmitOneLowTaskWithReportAndWave() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));
        claim();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> attempt = () -> {
                start.await();
                try { service.create(occurrence); return true; }
                catch (BusinessException rejected) { assertThat(rejected.getCode()).isEqualTo(409); return false; }
            };
            var first = pool.submit(attempt);
            var second = pool.submit(attempt);
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
        var created = reports.findByScheduledTaskIdOrderByCreatedAtDesc(schedule.getId());
        assertThat(created).hasSize(1);
        assertThat(created.get(0).getPendingTaskId()).isNull();
        assertSent(created.get(0).getExecutionTaskId(), created.get(0).getId());
        assertThat(schedules.findById(schedule.getId()).orElseThrow().getLastRunAt()).isNotNull();
        assertThat(count("SELECT COUNT(*) FROM task WHERE created_by=?", actor)).isOne();
    }

    @Test
    void reportFailureRollsBackTaskEvidenceAndPreventsAfterCommitSend() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));
        claim();
        doAnswer(call -> {
            assertThat(count("SELECT COUNT(*) FROM ai_schedule_wave WHERE occurrence_id=?", occurrence)).isOne();
            throw new IllegalStateException("report unavailable");
        }).when(reports).saveAndFlush(any());
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("report unavailable");
        assertThat(schedules.findById(schedule.getId()).orElseThrow().getLastRunAt()).isNull();
        assertUnbound();
    }

    @Test
    void editAfter449RollbackIsSeenBeforeAnyConfirmationIsCreated() throws Exception {
        claim();
        when(risks.assessScript(SCRIPT)).thenAnswer(call -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) independent(() ->
                            jdbc.update("UPDATE ai_scheduled_task SET enabled=FALSE WHERE id=?", schedule.getId()));
                }
            });
            return RiskAssessment.of(RiskLevel.HIGH, List.of());
        });
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
        assertThat(schedules.findById(schedule.getId()).orElseThrow().getEnabled()).isFalse();
        verify(risks, times(1)).assessScript(SCRIPT);
        assertUnbound();
    }

    @Test
    void bannedScriptCannotBecomeAPendingApproval() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.BANNED, List.of()));
        claim();
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(449));
        assertUnbound();
    }

    @Test
    void manualTriggerCannotBorrowAnotherRequesterOrDisappearAtAdmission() throws Exception {
        schedule.setEnabled(false);
        claim();
        jdbc.update("UPDATE ai_schedule_occurrence SET requested_by=? WHERE id=?", actor + 1, occurrence);
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_schedule_occurrence SET trigger_kind=NULL,requested_by=NULL WHERE id=?", occurrence);
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOf(BusinessException.class);
        verify(risks, never()).assessScript(anyString());
        assertUnbound();
    }

    @Test
    void offlineOrReplacedClaimedHostFailsBeforeTheRiskGate() throws Exception {
        claim();
        jdbc.update("UPDATE agent SET status=0 WHERE id=?", host);
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE agent SET status=1 WHERE id=?", host);
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id=?", host);
        assertThatThrownBy(() -> service.create(occurrence)).isInstanceOf(BusinessException.class);
        verify(risks, never()).assessScript(anyString());
        assertUnbound();
    }

    @Test
    void onlyPersonalDecisionRebindsTheOriginalReportAndConsumesSignedManualScopeOnce() throws Exception {
        schedule.setEnabled(false);
        var result = service.create(claim());
        String pending = result.task().getId();
        var evidence = evidence(pending);
        assertThat(signatures.valid(evidence)).isTrue();
        assertThat(evidence.getTargetsJson()).contains(occurrence, "manual:").doesNotContain(SCRIPT);
        var summary = decisions.summary(pending);
        assertThat(summary.confirmable()).isTrue();
        assertThat(summary.scriptPreview()).isEqualTo("redacted");
        assertThat(summary.targets()).containsExactly(new Target(host, 7));
        long other = user();
        assertThatThrownBy(() -> decisions.confirm(pending, other)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> decisions.confirmAutomatically(pending, actor, "chat", 1)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> decisions.confirmForOpsPlan(pending, actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> decisions.confirm(pending, actor, Decision.ALWAYS)).isInstanceOf(BusinessException.class);
        assertWaiting(result);

        var executed = tasks.confirmExecution(pending, actor);
        assertThat(executed.getId()).isNotEqualTo(pending);
        assertThat(executed.getName()).hasSize(128);
        assertThat(evidence(pending).getDispatchedTaskId()).isEqualTo(executed.getId());
        assertThat(evidence(pending).getConsumedAt()).isNotNull();
        assertThat(decisions.summary(pending).status()).isEqualTo("confirmed");
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        assertThat(count("SELECT COUNT(*) FROM ai_schedule_occurrence WHERE id=? AND pending_task_id=?",
                occurrence, pending)).isOne();
        assertThat(reports.findById(result.report().getId()).orElseThrow().getPendingTaskId()).isEqualTo(pending);
        assertSent(executed.getId(), result.report().getId());
    }

    @Test
    void staleJpaViewCannotHideScriptRevocationAndRollbackClosesOnlyTheStaleApproval() throws Exception {
        var result = service.create(claim());
        var outer = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            schedules.findById(schedule.getId()).orElseThrow();
            independent(() -> jdbc.update("UPDATE ai_scheduled_task SET script_template='changed' WHERE id=?",
                    schedule.getId()));
            decisions.confirm(result.task().getId(), actor);
        })).isInstanceOf(BusinessException.class);
        assertInvalidated(result);
        jdbc.update("UPDATE ai_scheduled_task SET script_template=? WHERE id=?", SCRIPT, schedule.getId());
        assertThatThrownBy(() -> decisions.confirm(result.task().getId(), actor)).isInstanceOf(BusinessException.class);
        assertNoJobs();
    }

    @Test
    void staleJpaViewCannotHideAccountRevocationAtConfirmation() throws Exception {
        var result = service.create(claim());
        var outer = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            users.findById(actor).orElseThrow();
            independent(() -> jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", actor));
            decisions.confirm(result.task().getId(), actor);
        })).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        assertWaiting(result);
    }

    @ParameterizedTest
    @ValueSource(strings = {"definition_version=2", "enabled=FALSE", "created_by=created_by+1",
            "execution_user_id=created_by+1", "target_ids='elsewhere'", "task_type='SECURITY_SCAN'",
            "script_template='changed'"})
    void sweepClosesChangedDefinitionsWithoutAnEditCallbackOrApprovalAttempt(String change) throws Exception {
        var result = service.create(claim());
        jdbc.update("UPDATE ai_scheduled_task SET " + change + " WHERE id=?", schedule.getId());
        tracker.refresh();
        assertInvalidated(result);
        tracker.reconcileDefinition(schedule.getId());
        verify(audit).logSync(eq(actor), anyString(), eq("DISPATCH_CONFIRMATION_INVALIDATE"), eq("task"),
                eq(result.task().getId()), contains("SCHEDULE_DEFINITION_CHANGED"), isNull(), eq("invalid"));
    }

    @Test
    void pausedManualApprovalSurvivesRechecksButAnEditFreesOnlyANewRequestKey() {
        schedule.setEnabled(false);
        schedule = schedules.saveAndFlush(schedule);
        long id = schedule.getId();
        occurrence = claims.manual(id, 1, actor, "original");
        var result = service.create(occurrence);
        tracker.refresh();
        tracker.reconcileDefinition(id);
        assertWaiting(result);
        jdbc.update("UPDATE ai_scheduled_task SET definition_version=2 WHERE id=?", id);
        tracker.reconcileDefinition(id);
        assertInvalidated(result);
        assertThat(claims.manual(id, 2, actor, "original")).isNull();
        assertThat(claims.manual(id, 2, actor, "new")).isNotNull().isNotEqualTo(occurrence);
        assertThat(occurrences.list(id, 10)).extracting(AiScheduleOccurrenceService.Occurrence::state)
                .containsExactlyInAnyOrder("CANCELLED", "CLAIMED");
    }

    @Test
    void deletionCleanupRollsBackOnAuditFailureAndIsRetriedByTheSweep() throws Exception {
        var result = service.create(claim());
        schedules.deleteById(schedule.getId());
        doThrow(new IllegalStateException("audit unavailable")).doNothing().when(audit).logSync(eq(actor), anyString(),
                eq("DISPATCH_CONFIRMATION_INVALIDATE"), anyString(), anyString(), anyString(), isNull(), anyString());
        tracker.reconcileDefinition(schedule.getId());
        assertWaiting(result);
        tracker.refresh();
        assertInvalidated(result);
    }

    @Test
    void competingDecisionKeepsItsConfirmationAndCanCommitTheOnlyDispatch() throws Exception {
        var result = service.create(claim());
        String pending = result.task().getId();
        jdbc.update("UPDATE ai_scheduled_task SET script_template='changed' WHERE id=?", schedule.getId());
        var executed = new TransactionTemplate(transactions).execute(tx -> {
            var decision = evidence(pending);
            assertThat(confirmations.tryLockScheduledDecision(decision.getId(), pending, decision.getExpiresAt())).isPresent();
            // The independent sweep sees the stale definition while the owner has the decision lock.
            tracker.refresh();
            assertWaiting(result);
            assertThat(count("""
                    SELECT COUNT(*) FROM ai_schedule_occurrence WHERE id=? AND next_check_at<=CURRENT_TIMESTAMP(6)
                    """, occurrence)).isOne();
            jdbc.update("UPDATE ai_scheduled_task SET script_template=? WHERE id=?", SCRIPT, schedule.getId());
            return decisions.confirm(pending, actor);
        });
        schedules.deleteById(schedule.getId());
        tracker.reconcileDefinition(schedule.getId());
        assertThat(evidence(pending).getDispatchedTaskId()).isEqualTo(executed.getId());
        assertSent(executed.getId(), result.report().getId());
    }

    @Test
    void deletionCannotReleaseReservationsWhenAnUnexpectedWaveExists() throws Exception {
        var result = service.create(claim());
        String pending = result.task().getId();
        jdbc.update("INSERT INTO ai_schedule_reservation VALUES('global:1',?)", occurrence);
        jdbc.update("INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no) VALUES(?,?,?,0)",
                "unknown-" + occurrence, occurrence, pending);
        schedules.deleteById(schedule.getId());
        tracker.reconcileDefinition(schedule.getId());
        tracker.refresh();
        assertThat(occurrences.active(schedule.getId())).isTrue();
        assertThat(count("SELECT COUNT(*) FROM ai_schedule_reservation WHERE occurrence_id=?", occurrence)).isOne();
        assertThat(evidence(pending).getStatus()).isEqualTo("pending");
        assertThat(taskRows.findById(pending).orElseThrow().getStatus()).isEqualTo(6);
        jdbc.update("UPDATE dispatch_confirmation SET status='expired' WHERE pending_task_id=?", pending);
        jdbc.update("UPDATE ai_schedule_occurrence SET next_check_at=CURRENT_TIMESTAMP(6) WHERE id=?", occurrence);
        tracker.refresh();
        assertThat(occurrences.list(schedule.getId(), 1).get(0).state()).isEqualTo("UNKNOWN");
        assertThat(occurrences.active(schedule.getId())).isTrue();
        assertThat(count("SELECT COUNT(*) FROM ai_schedule_reservation WHERE occurrence_id=?", occurrence)).isOne();
        verifyNoInteractions(socket);
    }

    @Test
    void staleDefinitionCannotReleaseAnOccurrenceWithDispatchEvidence() throws Exception {
        var result = service.create(claim());
        String pending = result.task().getId();
        jdbc.update("UPDATE dispatch_confirmation SET dispatched_task_id='uncertain' WHERE pending_task_id=?", pending);
        schedules.deleteById(schedule.getId());
        tracker.reconcileDefinition(schedule.getId());
        tracker.refresh();
        assertThat(occurrences.active(schedule.getId())).isTrue();
        assertThat(occurrences.list(schedule.getId(), 1).get(0).state()).isEqualTo("UNKNOWN");
        assertThat(evidence(pending).getStatus()).isEqualTo("pending");
        assertThat(taskRows.findById(pending).orElseThrow().getStatus()).isEqualTo(6);
        assertNoJobs();
    }

    @Test
    void changedHostCoverageAloneDoesNotInvalidateTheDefinition() throws Exception {
        var result = service.create(claim());
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id=?", host);
        assertThatThrownBy(() -> decisions.confirm(result.task().getId(), actor)).isInstanceOf(BusinessException.class);
        tracker.refresh();
        assertWaiting(result);
        decisions.reject(result.task().getId(), actor);
        assertThat(evidence(result.task().getId()).getStatus()).isEqualTo("rejected");
        assertNoJobs();
    }

    @Test
    void onlyWaitingMayAdvanceAndChangingTheSignedSlotInvalidatesThePreview() throws Exception {
        var result = service.create(claim());
        String pending = result.task().getId();
        jdbc.update("UPDATE ai_schedule_occurrence SET state='UNKNOWN' WHERE id=?", occurrence);
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_schedule_occurrence SET state='WAITING' WHERE id=?", occurrence);
        assertWaiting(result);
        var c = evidence(pending);
        c.setTargetsJson(c.getTargetsJson().replace(occurrence, UUID.randomUUID().toString()));
        confirmations.saveAndFlush(c);
        var summary = decisions.summary(pending);
        assertThat(summary.confirmable()).isFalse();
        assertThat(summary.targets()).isNull();
        assertThat(summary.scriptPreview()).isNull();
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        assertWaiting(result);
    }

    @Test
    void validLegacySignatureWithoutOccurrenceScopeCannotAuthorizeDispatchOrBypassGate() throws Exception {
        var result = service.create(claim());
        var pending = result.task().getId();
        var c = evidence(pending);
        c.setTargetsJson(json.writeValueAsString(List.of(new Target(host, 7))));
        c.setIntentHmac(signatures.sign(c));
        confirmations.saveAndFlush(c);
        assertThat(decisions.summary(pending).confirmable()).isFalse();
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        assertWaiting(result);
        c = evidence(pending);
        c.setStatus("approved");
        c.setDecidedAt(LocalDateTime.now());
        c.setDecidedBy(actor);
        confirmations.saveAndFlush(c);
        String ref = "dispatch_confirmation:" + c.getId();
        var request = new TaskCreateRequest();
        request.setName("replay");
        request.setAgentIds(List.of(host));
        request.setScriptContent(SCRIPT);
        request.setTimeoutSeconds(120);
        assertThatThrownBy(() -> tasks.createAndDispatch(request, actor, DispatchAuthority.HUMAN_APPROVED, ref))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(449));
        assertThat(evidence(pending).getConsumedAt()).isNull();
        assertNoJobs();
    }

    @Test
    void swappedOccurrenceOrMissingSnapshotBindingRollsBackApprovalJobsAndReservations() throws Exception {
        var result = service.create(claim());
        var pending = result.task().getId();
        jdbc.update("UPDATE ai_schedule_occurrence SET planned_epoch=planned_epoch+1 WHERE id=?", occurrence);
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        jdbc.update("UPDATE ai_schedule_occurrence SET planned_epoch=planned_epoch-1 WHERE id=?", occurrence);
        assertWaiting(result);
        jdbc.update("DELETE FROM ai_inspect_report_task_binding WHERE report_id=?", result.report().getId());
        assertThatThrownBy(() -> decisions.confirm(pending, actor)).isInstanceOf(BusinessException.class);
        verify(audit).logSync(eq(actor), anyString(), eq("SCRIPT_DISPATCH"), eq("task"), anyString(),
                contains("HUMAN_APPROVED"), isNull(), eq("success"));
        jdbc.update("INSERT INTO ai_inspect_report_task_binding(report_id,task_id) VALUES(?,?)",
                result.report().getId(), pending);
        assertWaiting(result);
    }

    @Test
    void lateAuditFailureRestoresPendingEvidenceReportSnapshotAndOccurrenceTogether() throws Exception {
        var result = service.create(claim());
        doAnswer(call -> {
            assertThat(count("SELECT COUNT(*) FROM ai_schedule_occurrence WHERE id=? AND state='SENT'",
                    occurrence)).isOne();
            assertThat(count("""
                    SELECT COUNT(*) FROM ai_inspect_report r JOIN ai_inspect_report_task_binding b ON b.report_id=r.id
                    WHERE r.id=? AND r.status='running' AND b.task_id=r.execution_task_id
                    """, result.report().getId())).isOne();
            throw new IllegalStateException("audit unavailable");
        }).when(audit).logSync(eq(actor), anyString(), eq("DISPATCH_CONFIRMATION_APPROVE"), anyString(),
                anyString(), anyString(), isNull(), eq("success"));
        assertThatThrownBy(() -> decisions.confirm(result.task().getId(), actor)).isInstanceOf(IllegalStateException.class)
                .hasMessage("audit unavailable");
        assertWaiting(result);
    }

    private void independent(Runnable work) {
        var tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> work.run());
    }

    private DispatchConfirmation evidence(String pending) {
        return confirmations.findByPendingTaskId(pending).orElseThrow();
    }

    private int count(String query, Object... args) {
        return jdbc.queryForObject(query, Integer.class, args);
    }

    private void assertNoJobs() {
        assertThat(count("SELECT COUNT(*) FROM job WHERE agent_id=?", host)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ai_schedule_wave WHERE occurrence_id=?", occurrence)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ai_schedule_reservation WHERE occurrence_id=?", occurrence)).isZero();
        verify(socket, never()).dispatchJobDetailed(eq(host), any(), anyString(), anyInt(), anyLong(), anyBoolean());
    }

    private void assertUnbound() {
        assertThat(count("""
                SELECT COUNT(*) FROM ai_schedule_occurrence WHERE id=? AND state='CLAIMED' AND report_id IS NULL
                AND pending_task_id IS NULL AND task_id IS NULL
                """, occurrence)).isOne();
        assertThat(count("SELECT COUNT(*) FROM task WHERE created_by=?", actor)).isZero();
        assertThat(count("SELECT COUNT(*) FROM dispatch_confirmation WHERE submitted_by=?", actor)).isZero();
        assertThat(count("SELECT COUNT(*) FROM task_target_snapshot_item WHERE agent_id=?", host)).isZero();
        assertThat(reports.findByScheduledTaskIdOrderByCreatedAtDesc(schedule.getId())).isEmpty();
        assertNoJobs();
    }

    private void assertWaiting(InspectExecutionService.Execution result) {
        String pending = result.task().getId();
        assertThat(evidence(pending).getStatus()).isEqualTo("pending");
        assertThat(evidence(pending).getConsumedAt()).isNull();
        assertThat(taskRows.findById(pending).orElseThrow().getApprovalStatus()).isEqualTo("pending");
        assertThat(count("""
                SELECT COUNT(*) FROM ai_schedule_occurrence o JOIN ai_inspect_report r ON r.id=o.report_id
                JOIN ai_inspect_report_task_binding b ON b.report_id=r.id AND b.task_id=o.task_id
                WHERE o.id=? AND o.state='WAITING' AND o.active_schedule_id=o.scheduled_task_id
                  AND o.report_id=? AND o.task_id=? AND o.pending_task_id=o.task_id AND o.next_check_at IS NOT NULL
                  AND r.pending_task_id=o.task_id AND r.status='pending_confirmation' AND r.execution_task_id IS NULL
                """, occurrence, result.report().getId(), pending)).isOne();
        assertThat(count("SELECT COUNT(*) FROM task WHERE created_by=?", actor)).isOne();
        assertThat(count("SELECT COUNT(*) FROM task_target_snapshot_item WHERE agent_id=?", host)).isOne();
        assertNoJobs();
    }

    private void assertInvalidated(InspectExecutionService.Execution result) {
        String pending = result.task().getId();
        var approval = evidence(pending);
        assertThat(approval.getStatus()).isEqualTo("invalid");
        assertThat(approval.getDecidedBy()).isNull();
        assertThat(approval.getConsumedAt()).isNull();
        assertThat(approval.getDispatchedTaskId()).isNull();
        assertThat(signatures.valid(approval)).isTrue();
        assertThat(decisions.summary(pending).confirmable()).isFalse();
        verify(notifications).resolveRequest(approval.getId());
        assertThat(count("""
                SELECT COUNT(*) FROM ai_schedule_occurrence o JOIN ai_inspect_report r ON r.id=o.report_id
                JOIN ai_inspect_report_task_binding b ON b.report_id=r.id AND b.task_id=o.task_id
                JOIN task t ON t.id=b.task_id
                WHERE o.id=? AND o.state='CANCELLED' AND o.error='CONFIRMATION_INVALID'
                  AND o.active_schedule_id IS NULL AND o.next_check_at IS NULL
                  AND o.report_id=? AND o.pending_task_id=? AND o.task_id=o.pending_task_id
                  AND r.pending_task_id=t.id AND r.status='invalid' AND r.execution_task_id IS NULL
                  AND r.postprocess_state IS NULL AND t.status=5 AND t.approval_status='invalid'
                  AND t.started_at IS NULL AND t.finished_at IS NOT NULL
                """, occurrence, result.report().getId(), pending)).isOne();
        assertNoJobs();
    }

    private void assertSent(String executed, long report) {
        assertThat(count("""
                SELECT COUNT(*) FROM ai_schedule_occurrence o JOIN ai_inspect_report r ON r.id=o.report_id
                JOIN ai_inspect_report_task_binding b ON b.report_id=r.id AND b.task_id=o.task_id
                JOIN task t ON t.id=b.task_id JOIN ai_schedule_wave w ON w.task_id=t.id AND w.occurrence_id=o.id
                JOIN task_target_snapshot_item i ON i.task_id=t.id
                WHERE o.id=? AND o.task_id=? AND o.report_id=? AND o.state='SENT' AND t.source='scheduled'
                  AND o.next_check_at IS NOT NULL AND o.active_schedule_id=o.scheduled_task_id
                  AND r.status='running' AND r.execution_task_id=t.id AND t.created_by=?
                  AND i.agent_id=? AND i.generation=7 AND w.released=TRUE
                """, occurrence, executed, report, actor, host)).isOne();
        assertThat(count("SELECT COUNT(*) FROM job WHERE agent_id=?", host)).isOne();
        verify(socket, timeout(5000)).dispatchJobDetailed(eq(host), any(), eq(SCRIPT), eq(120), eq(7L), eq(false));
    }
}
