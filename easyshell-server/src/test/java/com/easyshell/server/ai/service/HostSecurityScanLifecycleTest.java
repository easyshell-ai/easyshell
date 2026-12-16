package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.notification.HostSecurityNotificationEvent;
import com.easyshell.server.hostsecurity.notification.HostSecurityWaitingExpiryService;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.service.HostSecurityEvidence;
import com.easyshell.server.hostsecurity.service.HostSecurityScanAdmissionWriter;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.security.ScriptAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.DispatchConfirmationFailureAudit;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ContextConfiguration(classes = {ScheduledExecutionTestConfig.class, HostSecurityScanLifecycleTest.ScanRepositories.class})
@Import({HostSecurityScanService.class, HostSecurityWaitingExpiryService.class, AiSecurityScanRunListener.class,
        AiScheduleOccurrenceService.class, ChatTurnService.class, AiChatContinuationService.class,
        ContinuationResumer.class, AiChatQuestionService.class, DispatchConfirmationService.class,
        DispatchConfirmationFailureAudit.class})
@RecordApplicationEvents
class HostSecurityScanLifecycleTest {
    @TestConfiguration
    @EnableJpaRepositories(basePackageClasses = HostSecurityScanRepository.class)
    static class ScanRepositories {}

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.jpa.properties.hibernate.hbm2ddl.auto", () -> "none");
    }

    @Autowired HostSecurityScanService service;
    @Autowired HostSecurityWaitingExpiryService expiry;
    @Autowired HostSecurityScanRepository scans;
    @Autowired HostSecurityScanTargetRepository targets;
    @Autowired AiScheduleOccurrenceService occurrences;
    @Autowired ChatTurnService turns;
    @Autowired AiChatContinuationService waits;
    @Autowired AiChatQuestionService questions;
    @Autowired ContinuationResumer resumer;
    @Autowired DispatchConfirmationService decisions;
    @Autowired TaskRepository tasks;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired ApplicationEvents events;
    @MockitoBean AiChatService chat;
    @MockitoBean AiChatRuns runs;
    @MockitoBean ChatNotificationService notifications;
    @MockitoBean AiSessionAccess access;
    @MockitoBean AgentExecutionResolver agents;
    @MockitoBean HostSecurityEvidence evidence;
    @MockitoBean HostSecurityScanAdmissionWriter admissions;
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

    private static final ActiveUser ACTOR = new ActiveUser(42L, "alice");
    private final String session = "scan_" + UUID.randomUUID();
    private final String origin = UUID.randomUUID().toString();
    private Long scanId;
    private String occurrence;

    @BeforeEach
    void setup() {
        // Immutable approval evidence is retained; each case gets a fresh session, task and run.
        jdbc.update("DELETE FROM ai_chat_continuation");
        jdbc.update("DELETE FROM ai_chat_question");
        jdbc.update("DELETE FROM ai_chat_run_attempt");
        jdbc.update("DELETE FROM ai_chat_turn");
        jdbc.update("DELETE FROM ai_schedule_occurrence");
        resumer.onStartup();
        User user = new User();
        user.setId(ACTOR.id());
        user.setUsername(ACTOR.username());
        when(users.requireActive(ACTOR.id())).thenReturn(user);
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 7L, true));
        when(hosts.isActiveGeneration(ACTOR.id(), "host", 7L)).thenReturn(true);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0));
    }

    private void create(HostSecurityScanType type) {
        var scan = new HostSecurityScan();
        scan.setScanType(type);
        scan.setActorUserId(ACTOR.id());
        scan.setAiSessionId(session);
        scan.setActiveSessionId(session);
        if (type == HostSecurityScanType.SCHEDULED) {
            occurrence = occurrences.claimSecurity(5L, "security:" + session, Instant.now(), 1, "{}", "{}");
            scan.setScheduledTaskId(5L);
            scan.setActiveScheduleKey(session);
            scan.setOccurrenceId(occurrence);
        }
        scan.setSubmissionKeyDigest("a".repeat(64 - session.length()) + session);
        scan.setRequestDigest("b".repeat(64));
        scan.setRequestSnapshotJson("{}");
        scanId = scans.saveAndFlush(scan).getId();
        targets.saveAndFlush(new HostSecurityScanTarget(scanId, "host", 7L));
        if (occurrence != null) occurrences.sentScan(occurrence, scanId, null);
    }

    private void start() {
        if (scanId == null) create(HostSecurityScanType.SCHEDULED);
        service.bindInitialRun(scanId, ACTOR.id(), session, origin, "test");
        turns.onRunStarted(session, ACTOR.id(), origin, null, null, true);
        if (occurrence != null) occurrences.attachRun(occurrence, origin);
    }

    private String createWait(String run, String kind, String ref, LocalDateTime deadline) {
        var payload = new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, "ip", "BUILD", "expert",
                "provider", "model", true, "EXECUTE",
                new ContinuationPayload.ScopePayload("GLOBAL", null, List.of(), null, List.of()),
                List.of(), List.of(), List.of(), "call", List.of(),
                new ContinuationPayload.LoopPayload(2, 0, 1, ""),
                new ContinuationPayload.GuardPayload(Map.of(), List.of()), null, null, -1, null, null);
        return waits.createWaiting(session, ACTOR.id(), run, "MAIN", kind, ref, "call",
                "fixture", payload, "fp", deadline);
    }

    private void publishWaiting(String run) {
        publisher.publishEvent(new ChatRunEndedEvent(session, run, "WAITING_INPUT", false, true));
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        if (occurrence != null) {
            assertThat(history().state()).isEqualTo("WAITING");
            assertThat(history().runId()).isEqualTo(run);
        }
    }

    private String createApproval(String run) {
        var request = new TaskCreateRequest();
        request.setName("scan check");
        request.setScriptContent("echo fixture");
        request.setAgentIds(List.of("host"));
        String task = decisions.submit(request, ACTOR.id(), "ai_auto", null).getId();
        createWait(run, "RISK_CONFIRMATION", task, StorageTime.now().plusMinutes(10));
        return task;
    }

    private String waitForApproval(String run) {
        String task = createApproval(run);
        publishWaiting(run);
        return task;
    }

    private HostSecurityScan scan() { return scans.findById(scanId).orElseThrow(); }
    private AiScheduleOccurrenceService.Occurrence history() { return occurrences.list(5L, 1).get(0); }

    private ChatTurnService.Turn admit(AiChatContinuationService.Row claim, String successor) {
        return new TransactionTemplate(transactions).execute(tx -> {
            assertThat(waits.bindSuccessor(claim, successor)).isTrue();
            return turns.registerResume(claim, successor, null, null);
        });
    }

    @ParameterizedTest
    @EnumSource(HostSecurityScanType.class)
    void stopRejectsTheCardWithoutWakingTheModelOrLeavingARetry(HostSecurityScanType type) {
        create(type);
        start();
        String task = waitForApproval(origin);
        String confirmation = decisions.summary(task).id();
        assertThatThrownBy(() -> service.stop(scanId, new ActiveUser(99L, "bob"), "test"))
                .isInstanceOf(BusinessException.class);
        assertThat(decisions.summary(task).confirmable()).isTrue();

        service.stop(scanId, ACTOR, "test");
        service.stop(scanId, ACTOR, "test");
        resumer.retryReady();
        assertThat(decisions.summary(task).confirmable()).isFalse();
        assertThat(tasks.findById(task).orElseThrow().getApprovalStatus()).isEqualTo("rejected");
        assertThatThrownBy(() -> decisions.confirmAutomatically(task, ACTOR.id(), session, 1)).isInstanceOf(BusinessException.class);
        assertThat(waits.findByWaitRef(task).state()).isEqualTo("CANCELLED");
        assertThat(waits.findByWaitRef(task).successorRunId()).isNull();
        assertThat(turns.current(session).status()).isEqualTo("CANCELLED");
        assertThat(turns.attempts(turns.current(session).id())).hasSize(1);
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.CANCELLED);
        assertThat(scan().getActiveScheduleKey()).isNull();
        if (type == HostSecurityScanType.SCHEDULED) assertThat(history().state()).isEqualTo("CANCELLED");
        else assertThat(occurrences.list(5L, 1)).isEmpty();
        verify(notifications).resolveRequest(confirmation);
        verify(chat, never()).resumeChatRun(any(AiChatContinuationService.Row.class));
        verifyNoInteractions(dispatcher);
    }

    @Test
    void stopRetiresTheCardWhileTheOriginIsStillDraining() {
        start();
        String task = createApproval(origin);
        when(runs.activeRunId(session)).thenReturn(origin);
        assertThat(service.stop(scanId, ACTOR, "test").getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        verify(chat).stopRun(origin, ACTOR.id());
        assertThat(decisions.summary(task).confirmable()).isFalse();
        assertThat(waits.findByWaitRef(task).state()).isEqualTo("CANCELLED");
        assertThat(history().state()).isEqualTo("SENT");
        publisher.publishEvent(new ChatRunEndedEvent(session, origin, "CANCELLED", true, false));
        assertThat(history().state()).isEqualTo("CANCELLED");
        verify(chat, never()).resumeChatRun(any(AiChatContinuationService.Row.class));
    }

    @Test
    void stopRollsBackTheWaitAndTheDecisionTogetherOnAuditFailure() {
        start();
        String task = waitForApproval(origin);
        doThrow(new IllegalStateException("audit unavailable")).when(audit).logSync(eq(ACTOR.id()), anyString(),
                eq("DISPATCH_CONFIRMATION_REJECT"), eq("task"), eq(task), anyString(), isNull(), eq("success"));
        assertThatThrownBy(() -> service.stop(scanId, ACTOR, "test")).isInstanceOf(IllegalStateException.class);
        assertThat(decisions.summary(task).confirmable()).isTrue();
        assertThat(waits.findByWaitRef(task).state()).isEqualTo("WAITING");
        assertThat(turns.current(session).status()).isEqualTo("WAITING_APPROVAL");
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.WAITING);
        assertThat(history().state()).isEqualTo("WAITING");
    }

    @Test
    void ordinaryRejectionResumesTwiceAndCompletionUsesTheFinalAttempt() {
        start();
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call -> {
            AiChatContinuationService.Row claim = call.getArgument(0);
            assertThat(claim.answerJson()).contains("REJECTED");
            String successor = UUID.randomUUID().toString();
            turns.publish(admit(claim, successor));
            return successor;
        });
        String run = origin;
        for (int i = 0; i < 2; i++) {
            var prior = turns.current(session);
            String task = waitForApproval(run);
            decisions.reject(task, ACTOR.id());
            String next = waits.findByWaitRef(task).successorRunId();
            assertThat(next).isNotBlank().isNotEqualTo(run);
            turns.publish(prior);
            publisher.publishEvent(new ChatRunEndedEvent(session, run, "WAITING_INPUT", false, true));
            occurrences.attachRun(occurrence, origin);
            assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
            assertThat(scan().getAiRunId()).isEqualTo(next);
            assertThat(history().state()).isEqualTo("SENT");
            assertThat(history().runId()).isEqualTo(next);
            run = next;
        }
        var target = targets.findByScanId(scanId).get(0);
        when(evidence.evidence(any(), anyList())).thenReturn(
                List.of(new HostSecurityEvidence.Evidence("task", "job", target.getId())));
        publisher.publishEvent(new ChatRunEndedEvent(session, run, "COMPLETED", false, false));
        assertThat(turns.current(session).activeRunId()).isNull();
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.COMPLETED);
        assertThat(history().state()).isEqualTo("COMPLETED");
        assertThat(history().runId()).isEqualTo(run);
        assertThat(history().error()).isNull();
        verify(chat, times(2)).resumeChatRun(any(AiChatContinuationService.Row.class));
        verifyNoInteractions(dispatcher);
    }

    private void commitWithoutPublishingRunning() {
        start();
        String task = waitForApproval(origin);
        when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call -> {
            admit(call.getArgument(0), "successor");
            return "successor";
        });
        decisions.reject(task, ACTOR.id());
        assertThat(expiry.expireIfOverdue(scanId)).isFalse();
    }

    @Test
    void stopFindsACommittedSuccessorBeforeItsRunningEventAndWaitsForQuiescence() {
        commitWithoutPublishingRunning();
        when(runs.activeRunId(session)).thenReturn("successor");
        assertThat(service.stop(scanId, ACTOR, "test").getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
        verify(chat).stopRun("successor", ACTOR.id());
        assertThat(history().runId()).isEqualTo("successor");
        publisher.publishEvent(new ChatRunEndedEvent(session, "successor", "CANCELLED", true, false));
        assertThat(history().state()).isEqualTo("CANCELLED");
        assertThat(scan().getActiveSessionId()).isNull();
    }

    @Test
    void interruptedSuccessorStillClosesTheRightAttemptAfterAMissedRunningEvent() {
        commitWithoutPublishingRunning();
        turns.markRunFailed(session, "successor", "INTERRUPTED");
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
        assertThat(history().state()).isEqualTo("FAILED");
        assertThat(history().runId()).isEqualTo("successor");
    }

    @Test
    void stopInvalidatesAnAlreadyClaimedButUnboundResumption() {
        start();
        String task = waitForApproval(origin);
        decisions.reject(task, ACTOR.id());
        var claim = waits.findByWaitRef(task);
        assertThat(claim.state()).isEqualTo("RESUMING");
        service.stop(scanId, ACTOR, "test");
        assertThat(waits.bindSuccessor(claim, "late-successor")).isFalse();
        assertThat(waits.find(claim.id()).state()).isEqualTo("CANCELLED");
        assertThat(history().state()).isEqualTo("CANCELLED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"question", "continuation", "continuation-then-security", "security"})
    void unansweredQuestionHasOneOutcomeInEveryExpiryOrder(String first) {
        start();
        LocalDateTime past = StorageTime.now().minusDays(1);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                    state,request_version,created_at,expires_at)
                VALUES('question',?,?,'ASK','Continue?','{}','PENDING',1,?,?)
                """, session, origin, past.minusHours(1), past);
        String id = createWait(origin, "QUESTION", "question", past);
        publishWaiting(origin);
        switch (first) {
            case "question" -> questions.expirePending();
            case "continuation" -> {
                assertThat(waits.expireDue()).isEqualTo(1);
                turns.reconcile();
            }
            case "continuation-then-security" -> {
                assertThat(waits.expireDue()).isEqualTo(1);
                assertThat(expiry.expireIfOverdue(scanId)).isTrue();
            }
            case "security" -> assertThat(expiry.expireIfOverdue(scanId)).isTrue();
        }
        assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.PARTIAL);
        questions.expirePending();
        turns.reconcile();
        assertThat(expiry.expireIfOverdue(scanId)).isFalse();
        assertThat(waits.find(id).state()).isEqualTo("EXPIRED");
        assertThat(turns.current(session).status()).isEqualTo("CANCELLED");
        assertThat(scan().getActiveScheduleKey()).isNull();
        assertThat(history().state()).isEqualTo("WAITING_EXPIRED");
        assertThat(history().skipReason()).isEqualTo("QUESTION_EXPIRED");
        assertThat(events.stream(HostSecurityNotificationEvent.class))
                .extracting(HostSecurityNotificationEvent::dedupeKey)
                .containsExactly("scan:" + scanId + ":waiting-expired");
        verify(chat, never()).resumeChatRun(any(AiChatContinuationService.Row.class));
    }

    @Test
    void archiveBeforeChatAdmissionSettlesTheOccurrence() {
        create(HostSecurityScanType.SCHEDULED);
        service.finish(scanId, ACTOR, HostSecurityScanStatus.CANCELLED, "test");
        assertThat(history().state()).isEqualTo("CANCELLED");
        assertThat(history().runId()).isNull();
    }
}
