package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.*;
import com.easyshell.server.service.TaskDispatchQueue.Dispatch;
import com.easyshell.server.service.impl.TaskCounterService;
import com.easyshell.server.service.impl.TaskServiceImpl;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.AgentWebSocketHandler.DispatchFailure;
import com.easyshell.server.websocket.AgentWebSocketHandler.DispatchResult;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Drive committed callbacks explicitly; the real ledger, receipt protocol and counters use the final schema. */
@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ContextConfiguration(classes = ScheduledExecutionTestConfig.class)
@Import({ScheduledDispatchWaves.class, ScheduledScriptTargets.class, ScheduledExecutionBinding.class,
        InspectExecutionService.class, DispatchConfirmationService.class, DispatchConfirmationFailureAudit.class,
        JobSendLedger.class, AgentConnectionFence.class, HostIdentityService.class, HostAclService.class,
        TaskServiceImpl.class, TaskCounterService.class, TaskTargetSnapshotRepository.class, SensitiveDataFilter.class})
class ScheduledDispatchWavesTest {
    private static final AtomicLong IDS = new AtomicLong(1000);
    private static final String SCRIPT = "echo check";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.jpa.properties.hibernate.hbm2ddl.auto", () -> "none");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectMapper json;
    @Autowired DispatchConfirmationHmac signatures;
    @Autowired ScheduledScriptTargets targets;
    @Autowired ScheduledDispatchWaves waves;
    @Autowired InspectExecutionService execution;
    @Autowired TaskService tasks;
    @Autowired TaskCounterService counters;
    @Autowired AgentConnectionFence fence;
    @Autowired JobSendLedger ledger;
    @MockitoBean ScheduledConfirmationTracker tracker;
    @MockitoBean TaskDispatchQueue queue;
    @MockitoBean AgentWebSocketHandler socket;
    @MockitoBean TaskLogWebSocketHandler taskSocket;
    @MockitoBean CommandRiskEngine risks;
    @MockitoBean AiOpsRepairService repairs;
    @MockitoBean ScriptAccess scripts;
    @MockitoBean ClusterService clusters;
    @MockitoBean TagService tags;
    @MockitoBean LiteUserAccess users;
    @MockitoBean AuditLogService audit;
    @MockitoBean JwtUtils jwt;
    @MockitoBean AgentCredentialGenerationValidator credentials;

    private final ArrayDeque<Dispatch> ready = new ArrayDeque<>();
    private final long actor = IDS.incrementAndGet();

    @BeforeEach void setup() {
        // Keep immutable evidence. Each test uses fresh schedules, hosts and actors.
        jdbc.update("DELETE FROM ai_schedule_reservation");
        waves.reconcile();
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(?,?,'hash','USER',1)",
                actor, "owner-" + actor);
        var user = new User();
        user.setId(actor);
        user.setUsername("owner-" + actor);
        when(users.requireActive(actor)).thenReturn(user);
        when(repairs.allowTaskSend(anyString(), anyString(), eq(1L))).thenReturn(true);
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));
        when(queue.reserve(anyInt())).thenAnswer(call -> {
            var reservation = mock(TaskDispatchQueue.Reservation.class);
            doAnswer(stage -> {
                List<Dispatch> jobs = stage.getArgument(0);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) ready.addAll(jobs);
                    }
                });
                return null;
            }).when(reservation).stage(anyList());
            return reservation;
        });
        when(socket.dispatchJobDetailed(anyString(), any(), eq(SCRIPT), eq(120), eq(1L), eq(false)))
                .thenAnswer(call -> {
                    Job job = call.getArgument(1);
                    String claim = fence.withIdentity(job.getAgentId(), identity -> ledger.start(job.getId(),
                            job.getAgentId(), identity.generation(), "session", "BOUND", false, 120));
                    return claim == null ? DispatchResult.notSent(DispatchFailure.CLAIM_REJECTED, 1L, 1L, "BOUND")
                            : DispatchResult.sent();
                });
    }

    @Test void signedApprovalUsesTheIssuingClockEvenWhenTheSqlSessionIsHoursAhead() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        String id = claim("agent", hosts(1).get(0));
        Task pending = execution.create(id).task();
        Task task = tasks.confirmExecution(pending.getId(), actor);
        String signed = jdbc.queryForObject("SELECT targets_json FROM dispatch_confirmation WHERE pending_task_id=?",
                String.class, pending.getId());
        var scope = json.readValue(signed, ScheduledExecutionBinding.Scope.class);
        var binding = jdbc.queryForObject("""
                SELECT c.id,o.definition_snapshot_json,o.target_snapshot_json
                FROM ai_schedule_occurrence o JOIN dispatch_confirmation c ON c.pending_task_id=o.pending_task_id
                WHERE o.id=?
                """, (rs, n) -> new ScheduledSendGuard.Binding(scope, pending.getId(),
                "dispatch_confirmation:" + rs.getString(1), task.getId(), SCRIPT, task.getProvenanceJson(),
                rs.getString(2), rs.getString(3)), id);
        var guard = new ScheduledSendGuard(jdbc, json, targets, signatures);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.execute("SET TIME ZONE '+14:00'");
            try {
                assertThat(guard.currentReport(binding, 0, java.util.Set.copyOf(resources(id)))).isNotNull();
            } finally {
                jdbc.execute("SET TIME ZONE LOCAL");
            }
        });
    }

    @Test void repeatedPersonalDecisionsCannotBlockTheCommittedCanaryOrTheNextWave() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        String id = claim("agent", String.join(",", hosts(2)));
        String pending = execution.create(id).task().getId();
        Task task = tasks.confirmExecution(pending, actor);
        var sender = Executors.newSingleThreadExecutor();
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                assertThatThrownBy(() -> tasks.confirmExecution(pending, actor))
                        .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
                // Keep the rejected request's transaction open across the independent send claim.
                tx.setRollbackOnly();
                CompletableFuture.runAsync(() -> receipt(send(), 2, 0), sender).orTimeout(5, TimeUnit.SECONDS).join();
            });
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                assertThatThrownBy(() -> tasks.rejectExecution(pending, actor))
                        .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
                tx.setRollbackOnly();
                CompletableFuture.runAsync(waves::reconcile, sender).orTimeout(5, TimeUnit.SECONDS).join();
            });
            assertThat(ready).hasSize(1);
            receipt(send(), 2, 0);
            assertThat(attempts(task)).isEqualTo(2);
            counts(task, 2, 0, 2);
        } finally {
            sender.shutdownNow();
        }
    }

    @Test void wholeSetCommitsButOnlyCanaryThenCompleteSuccessfulWavesAreReleased() throws Exception {
        List<String> hosts = hosts(6);
        String id = claim("agent", String.join(",", hosts));
        Task task = execution.create(id).task();
        assertThat(task.getSource()).isEqualTo("scheduled");
        assertThat(jdbc.queryForObject("SELECT source FROM task WHERE id=?", String.class, task.getId())).isEqualTo("scheduled");
        assertThat(jdbc.queryForList("""
                SELECT w.wave_no FROM ai_schedule_wave w JOIN job j ON j.id=w.job_id
                WHERE j.task_id=? ORDER BY j.agent_id
                """, Integer.class, task.getId())).containsExactly(0, 1, 1, 1, 1, 2);
        assertThat(ready).hasSize(1);
        var canary = send();
        waves.reconcile();
        assertThat(ready).isEmpty();
        receipt(canary, 2, 0);
        var peer = peer();
        peer.reconcile();
        assertThat(ready).isEmpty();
        waves.reconcile();
        assertThat(ready).hasSize(4);
        for (int i = 0; i < 3; i++) receipt(send(), 2, 0);
        var last = send();
        waves.reconcile();
        assertThat(ready).isEmpty();
        receipt(last, 2, 0);
        waves.reconcile();
        waves.reconcile();
        assertThat(ready).hasSize(1);
        receipt(send(), 2, 0);
        counts(task, 6, 0, 2);
        assertThat(resources(id)).hasSize(7);
    }

    @Test void approvalReservesOnceAndFailureCancelsOnlyUnclaimedSiblingsAndLaterWaves() throws Exception {
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        String id = claim("agent", String.join(",", hosts(7)));
        Task pending = execution.create(id).task();
        assertThat(pending.getStatus()).isEqualTo(6);
        assertThat(resources(id)).isEmpty();
        assertThat(ready).isEmpty();
        Task task = tasks.confirmExecution(pending.getId(), actor);
        assertThat(task.getSource()).isEqualTo("scheduled");
        assertThat(task.getId()).isNotEqualTo(pending.getId());
        assertThat(ready).hasSize(1);
        receipt(send(), 2, 0);
        waves.reconcile();
        var running = send();
        receipt(send(), 3, 1);
        waves.reconcile();
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        counts(task, 1, 5, 1);
        assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        receipt(running, 2, 0);
        counts(task, 2, 5, 3);
        assertThat(attempts(task)).isEqualTo(3);
        assertThat(resources(id)).hasSize(8);
    }

    @Test void unknownAndLateSuccessBeforeFirstPollStillStopTheBatch() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        var canary = send();
        ledger.unknown(canary.jobId());
        receipt(canary, 2, 0);
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(ready).isEmpty();
        counts(task, 1, 2, 3);
    }

    @Test void crashAfterCanaryReceiptLosesHandoffAndExpiresOnlyTheHeldRemainder() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        String job = ready.remove().jobId();
        // Replay a committed pre-crash state with a successful receipt older than the handoff grace.
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,
                        auth_kind,state,started_at,lease_until)
                    SELECT id,?,task_id,agent_id,target_generation,'session','BOUND','SEND_STARTED',
                        TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6)),TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6))
                    FROM job WHERE id=?
                    """, UUID.randomUUID().toString(), job);
            jdbc.update("UPDATE job SET status=1,started_at=TIMESTAMPADD(SECOND,-60,CURRENT_TIMESTAMP(6)) WHERE id=?", job);
            jdbc.update("""
                    UPDATE job_send_attempt SET state='RESULT',result_status=2,result_exit_code=0,
                        finished_at=TIMESTAMPADD(SECOND,-30,CURRENT_TIMESTAMP(6)) WHERE job_id=?
                    """, job);
            counters.resolveSentJob(job, task.getId(), 2, 0, "done", null);
        });
        peer().reconcile();
        waves.reconcile();
        assertThat(ready).isEmpty();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isOne();
        counts(task, 1, 2, 3);
    }

    @Test void unknownRemainsUncountedAndLateReceiptCannotUndoTheHalt() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        Dispatch canary = send();
        ledger.unknown(canary.jobId());
        peer().reconcile();
        assertThat(halted(id)).isTrue();
        counts(task, 0, 2, 7);
        assertThat(resources(id)).hasSize(4);
        receipt(canary, 2, 0);
        waves.reconcile();
        counts(task, 1, 2, 3);
        assertThat(ready).isEmpty();
        assertThat(attempts(task)).isOne();
    }

    @Test void timeoutAndAmbiguousExitNeverPermitProgress() throws Exception {
        for (int status : List.of(4, 2)) {
            String id = claim("agent", String.join(",", hosts(3)));
            Task task = execution.create(id).task();
            receipt(send(), status, null);
            waves.reconcile();
            assertThat(halted(id)).isTrue();
            assertThat(ready).isEmpty();
            assertThat(attempts(task)).isOne();
        }
    }

    @Test void abandonedRecoveryIgnoresHeldJobsAndPeerExpiresLostQueueWithoutRebuildingIt() throws Exception {
        String id = claim("agent", String.join(",", hosts(5)));
        Task task = execution.create(id).task();
        var stale = ready.remove();
        jdbc.update("UPDATE job SET created_at=TIMESTAMPADD(MINUTE,-5,CURRENT_TIMESTAMP(6)) WHERE task_id=?", task.getId());
        ledger.recoverUnresolved();
        var peer = peer();
        peer.reconcile();
        assertThat(halted(id)).isFalse();
        assertThat(jdbc.queryForList("SELECT status FROM job WHERE task_id=?", Integer.class, task.getId()))
                .hasSize(5).containsOnly(0);
        jdbc.update("UPDATE ai_schedule_wave SET deadline=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE job_id=?",
                stale.jobId());
        peer.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(stale.execute().getAsBoolean()).isFalse();
        assertThat(attempts(task)).isZero();
        assertThat(ready).isEmpty();
        counts(task, 0, 5, 4);
    }

    @Test void missingWaveOrLostScopeDeniesEvenTheOriginalCallback() throws Exception {
        for (boolean missing : List.of(true, false)) {
            List<String> hosts = hosts(2);
            String id = claim("agent", String.join(",", hosts));
            Task task = execution.create(id).task();
            var canary = ready.remove();
            assertThat(ledger.start(canary.jobId(), hosts.get(0), 1, "session", "BOUND", false, 120)).isNull();
            if (missing) jdbc.update("DELETE FROM ai_schedule_wave WHERE job_id=?", canary.jobId());
            else jdbc.update("UPDATE host_identity SET generation=2 WHERE agent_id=?", hosts.get(1));
            assertThat(canary.execute().getAsBoolean()).isFalse();
            waves.reconcile();
            assertThat(halted(id)).isTrue();
            counts(task, 0, 2, 4);
            assertThat(attempts(task)).isZero();
        }
    }

    @Test void releasedCallbackCannotOutliveDefinitionOrRunTwice() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        var canary = send();
        assertThat(canary.execute().getAsBoolean()).isFalse();
        receipt(canary, 2, 0);
        waves.reconcile();
        jdbc.update("UPDATE ai_scheduled_task SET definition_version=2 WHERE created_by=?", actor);
        assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isOne();
        counts(task, 1, 2, 3);
    }

    @Test void lossOfCoverageAfterSuccessStopsBeforeReleasingTheNextWave() throws Exception {
        List<String> hosts = hosts(3);
        String id = claim("agent", String.join(",", hosts));
        Task task = execution.create(id).task();
        receipt(send(), 2, 0);
        jdbc.update("UPDATE agent SET status=0 WHERE id=?", hosts.get(2));
        waves.reconcile();
        assertThat(ready).isEmpty();
        assertThat(halted(id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT current_wave FROM ai_schedule_occurrence WHERE id=?", Integer.class, id)).isZero();
        counts(task, 1, 2, 3);
    }

    @Test void sendCannotWaitForAnEditorHoldingTheSchedule() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.queryForList("""
                    SELECT id FROM ai_scheduled_task WHERE id=(
                        SELECT scheduled_task_id FROM ai_schedule_occurrence WHERE id=?) FOR UPDATE
                    """, id);
            assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        });
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isZero();
        verify(socket).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
    }

    @Test void temporaryCursorLockRevalidatesTheCanaryAndCreatesOnlyOneAttempt() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        withLockedSchedule(id, "script_due_epoch=200", commit -> {
            commitAfterSkippedLock(commit, null);
            var canary = send();
            assertThat(canary.execute().getAsBoolean()).isFalse();
            verify(socket, times(2)).dispatchJobDetailed(anyString(), any(), eq(SCRIPT), eq(120), eq(1L), eq(false));
            receipt(canary, 2, 0);
        });
        assertThat(attempts(task)).isOne();
        counts(task, 1, 0, 1);
        waves.reconcile();
        assertThat(ready).hasSize(1);
        assertThat(halted(id)).isFalse();
    }

    @Test void committedDisableAfterBusySendCheckDeniesTheFreshClaim() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        withLockedSchedule(id, "enabled=FALSE", commit -> {
            commitAfterSkippedLock(commit, null);
            assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        });
        verify(socket, times(2)).dispatchJobDetailed(anyString(), any(), eq(SCRIPT), eq(120), eq(1L), eq(false));
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isZero();
        counts(task, 0, 2, 4);
    }

    @Test void deferredCallbackRechecksTheAclBeforeReenteringTheSocket() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        withLockedSchedule(id, "script_due_epoch=204", commit -> {
            commitAfterSkippedLock(() -> {
                commit.run();
                jdbc.update("UPDATE sys_user SET status=0 WHERE id=?", actor);
            }, null);
            assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        });
        verify(socket).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
        assertThat(jdbc.queryForObject("SELECT output FROM job WHERE task_id=? AND status=3", String.class,
                task.getId())).contains("permission");
        waves.reconcile();
        assertThat(attempts(task)).isZero();
        counts(task, 0, 2, 4);
    }

    @Test void missingScheduleIsNotLockContention() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        jdbc.update("DELETE FROM ai_scheduled_task WHERE created_by=?", actor);
        assertThat(ready.remove().execute().getAsBoolean()).isFalse();
        verify(socket).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isZero();
        counts(task, 0, 2, 4);
    }

    @Test void persistentContentionExhaustsOnlyTheLocalBudget() throws Exception {
        String id = claim("agent", String.join(",", hosts(2)));
        Task task = execution.create(id).task();
        withLockedSchedule(id, "script_due_epoch=201", commit ->
                assertThat(ready.remove().execute().getAsBoolean()).isFalse());
        verify(socket, atMost(6)).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
        assertThat(ready).isEmpty();
        waves.reconcile();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isZero();
        counts(task, 0, 2, 4);
    }

    @Test void busyMarkerCannotRetryAnUnknownOrOtherSocketOutcome() throws Exception {
        for (var outcome : List.of(DispatchResult.unknown(DispatchFailure.FENCE_FAILED),
                DispatchResult.notSent(DispatchFailure.NOT_CONNECTED, 1L, 1L, "BOUND"))) {
            String id = claim("agent", String.join(",", hosts(2)));
            Task task = execution.create(id).task();
            clearInvocations(socket);
            withLockedSchedule(id, "script_due_epoch=202", commit -> {
                commitAfterSkippedLock(commit, outcome);
                assertThat(ready.remove().execute().getAsBoolean()).isFalse();
            });
            verify(socket).dispatchJobDetailed(anyString(), any(), anyString(), anyInt(), anyLong(), anyBoolean());
            waves.reconcile();
            assertThat(halted(id)).isTrue();
            assertThat(attempts(task)).isZero();
        }
    }

    @Test void waveProgressDefersCursorContentionUntilTheNextSweepWithoutAnotherEnqueue() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        receipt(send(), 2, 0);
        withLockedSchedule(id, "script_due_epoch=203", commit -> assertWaveHeld(id));
        waves.reconcile();
        waves.reconcile();
        assertThat(ready).hasSize(2);
        assertThat(attempts(task)).isOne();
        verify(queue, times(1)).reserve(2);
    }

    @Test void deferredWaveCannotOutliveARealDefinitionEdit() throws Exception {
        String id = claim("agent", String.join(",", hosts(3)));
        Task task = execution.create(id).task();
        receipt(send(), 2, 0);
        withLockedSchedule(id, "definition_version=definition_version+1", commit -> assertWaveHeld(id));
        waves.reconcile();
        assertThat(ready).isEmpty();
        assertThat(halted(id)).isTrue();
        assertThat(attempts(task)).isOne();
        counts(task, 1, 2, 3);
    }

    private void assertWaveHeld(String id) {
        waves.reconcile();
        assertThat(ready).isEmpty();
        assertThat(halted(id)).isFalse();
        assertThat(jdbc.queryForObject("SELECT current_wave FROM ai_schedule_occurrence WHERE id=?", Integer.class, id)).isZero();
        verify(queue, never()).reserve(2);
    }

    // The edit commits between a real rejected ledger claim and the callback's next ACL check.
    private void commitAfterSkippedLock(Runnable commit, DispatchResult alternateOutcome) {
        var first = new AtomicBoolean(true);
        doAnswer(call -> {
            Job job = call.getArgument(1);
            String claim = fence.withIdentity(job.getAgentId(), identity -> ledger.start(job.getId(),
                    job.getAgentId(), identity.generation(), "session", "BOUND", false, 120));
            if (first.getAndSet(false)) {
                assertThat(claim).isNull();
                assertThat(fence.heldByCurrentThread()).isFalse();
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(ledger.hasAttempt(job.getId())).isFalse();
                commit.run();
                if (alternateOutcome != null) return alternateOutcome;
            }
            return claim == null ? DispatchResult.notSent(DispatchFailure.CLAIM_REJECTED, 1L, 1L, "BOUND")
                    : DispatchResult.sent();
        }).when(socket).dispatchJobDetailed(anyString(), any(), eq(SCRIPT), eq(120), eq(1L), eq(false));
    }

    private void withLockedSchedule(String id, String change, Consumer<Runnable> action) throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var editor = Executors.newSingleThreadExecutor();
        try {
            var editing = CompletableFuture.runAsync(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                assertThat(jdbc.update("UPDATE ai_scheduled_task SET " + change
                        + " WHERE id=(SELECT scheduled_task_id FROM ai_schedule_occurrence WHERE id=?)", id)).isOne();
                locked.countDown();
                try {
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }), editor);
            Runnable commit = () -> {
                release.countDown();
                editing.orTimeout(5, TimeUnit.SECONDS).join();
            };
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                action.accept(commit);
            } finally {
                commit.run();
            }
        } finally {
            editor.shutdownNow();
        }
    }

    @Test void conflictingHostsGroupsAndGlobalCapacityRollBackAllJobsAndQueueEntries() throws Exception {
        String host = hosts(1).get(0);
        long group = IDS.incrementAndGet();
        jdbc.update("INSERT INTO cluster(id,name,membership_revision) VALUES(?,?,1)", group, "group-" + group);
        jdbc.update("INSERT INTO cluster_agent(cluster_id,agent_id) VALUES(?,?)", group, host);
        String id = claim("cluster", Long.toString(group));
        execution.create(id);
        assertThat(resources(id)).contains("cluster:" + group, "host:" + host);
        rejected(claim("agent", host));
        jdbc.update("UPDATE cluster_agent SET agent_id=? WHERE cluster_id=?", hosts(1).get(0), group);
        rejected(claim("cluster", Long.toString(group)));
        for (int i = 0; i < 3; i++) execution.create(claim("agent", hosts(1).get(0)));
        rejected(claim("agent", hosts(1).get(0)));
        assertThat(ready).hasSize(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task WHERE created_by=?", Integer.class, actor)).isEqualTo(4);
    }

    @Test void busyHostRollsBackConsumptionOfThePersonalApproval() throws Exception {
        String host = hosts(1).get(0);
        execution.create(claim("agent", host));
        when(risks.assessScript(SCRIPT)).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        String id = claim("agent", host);
        Task pending = execution.create(id).task();
        assertThatThrownBy(() -> tasks.confirmExecution(pending.getId(), actor)).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM ai_schedule_occurrence o JOIN dispatch_confirmation c
                  ON c.pending_task_id=o.pending_task_id JOIN task t ON t.id=o.task_id
                WHERE o.id=? AND o.state='WAITING' AND o.task_id=c.pending_task_id AND t.status=6
                  AND c.status='pending' AND c.consumed_at IS NULL AND c.dispatched_task_id IS NULL
                """, Integer.class, id)).isOne();
        assertThat(resources(id)).isEmpty();
        assertThat(ready).hasSize(1);
    }

    private void rejected(String occurrence) {
        assertThatThrownBy(() -> execution.create(occurrence)).isInstanceOf(BusinessException.class);
        assertThat(resources(occurrence)).isEmpty();
        assertThat(jdbc.queryForList("SELECT job_id FROM ai_schedule_wave WHERE occurrence_id=?", occurrence)).isEmpty();
    }

    private ScheduledDispatchWaves peer() {
        return new ScheduledDispatchWaves(jdbc, transactions, queue, counters, json, targets, signatures);
    }

    private List<String> hosts(int count) {
        String prefix = "host-" + IDS.incrementAndGet() + "-";
        return IntStream.range(0, count).mapToObj(i -> {
            String id = prefix + i;
            jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.1',1)", id, id);
            jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,1)", id);
            return id;
        }).toList();
    }

    private String claim(String type, String selectors) throws Exception {
        var schedule = new AiScheduledTask();
        schedule.setId(IDS.incrementAndGet());
        schedule.setTaskType("custom");
        schedule.setTargetType(type);
        schedule.setTargetIds(selectors);
        schedule.setScriptTemplate(SCRIPT);
        schedule.setCreatedBy(actor);
        jdbc.update("""
                INSERT INTO ai_scheduled_task(id,name,task_type,target_type,target_ids,script_template,
                    enabled,created_by,cron_expression,definition_version)
                VALUES(?,'scheduled','custom',?,?,?,TRUE,?,'0 * * * * *',1)
                """, schedule.getId(), type, selectors, SCRIPT, actor);
        var snapshot = targets.capture(schedule);
        assertThat(snapshot.complete()).isTrue();
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO ai_schedule_occurrence(id,slot_key,scheduled_task_id,active_schedule_id,state,
                    planned_epoch,definition_version,definition_snapshot_json,target_snapshot_json,next_check_at)
                VALUES(?,'cron:100',?,?,'CLAIMED',100,1,?,?,TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6)))
                """, id, schedule.getId(), schedule.getId(),
                json.writeValueAsString(ScheduledScriptIntent.of(schedule, false, SCRIPT)), json.writeValueAsString(snapshot));
        return id;
    }

    private Dispatch send() {
        Dispatch job = ready.remove();
        assertThat(job.execute().getAsBoolean()).isTrue();
        assertThat(ledger.hasAttempt(job.jobId())).isTrue();
        return job;
    }

    private void receipt(Dispatch job, int status, Integer exit) {
        var result = JobResultRequest.builder().jobId(job.jobId()).status(status).exitCode(exit).output("done").build();
        String host = jdbc.queryForObject("SELECT agent_id FROM job WHERE id=?", String.class, job.jobId());
        assertThat(ledger.result(result, host, 1, "session")).isTrue();
        assertThat(ledger.result(result, host, 1, "session")).isFalse();
    }

    private void counts(Task task, int success, int failed, int status) {
        var counts = jdbc.queryForObject("SELECT success_count,failed_count,status FROM task WHERE id=?",
                (rs, n) -> List.of(rs.getInt(1), rs.getInt(2), rs.getInt(3)), task.getId());
        assertThat(counts).containsExactly(success, failed, status);
    }

    private boolean halted(String id) {
        return jdbc.queryForObject("SELECT halted FROM ai_schedule_occurrence WHERE id=?", Boolean.class, id);
    }

    private List<String> resources(String id) {
        return jdbc.queryForList("SELECT resource_key FROM ai_schedule_reservation WHERE occurrence_id=?", String.class, id);
    }

    private int attempts(Task task) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE task_id=?", Integer.class, task.getId());
    }
}
