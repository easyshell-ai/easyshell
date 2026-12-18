package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentExecutionResolver;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.orchestrator.AgentEvent;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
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
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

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
    @Autowired AiChatSessionRepository sessions;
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
            scan.setDefinitionSnapshotJson(definition());
            occurrence = occurrences.claimSecurity(5L, "security:" + session, Instant.now(), 1, definition(), "{}", ScheduleTrigger.TIMER);
            scan.setScheduledTaskId(5L);
            scan.setActiveScheduleKey(session);
            scan.setOccurrenceId(occurrence);
        }
        scan.setSubmissionKeyDigest("a".repeat(64 - session.length()) + session);
        scan.setRequestDigest("b".repeat(64));
        scan.setRequestSnapshotJson("{}");
        scanId = scans.saveAndFlush(scan).getId();
        targets.saveAndFlush(new HostSecurityScanTarget(scanId, "host", 7L));
    }

    private String definition() {
        return """
                {"schemaVersion":2,"trigger":{"kind":"TIMER"},"scanType":"SCHEDULED","scheduledTaskId":5,"occurrenceKey":"security:%s",
                 "manual":false,"definitionVersion":1,"executionActor":%d}
                """.formatted(session, ACTOR.id());
    }

    private void bindOccurrence() {
        var schedule = new ChatLaunch.Schedule(5, occurrence, 1, ScheduleTrigger.TIMER);
        occurrences.bindScan(new ChatLaunch.Investigation(scanId, ACTOR.id(), session, null, schedule),
                "security:" + session, definition(), origin);
    }

    private void start() {
        if (scanId == null) create(HostSecurityScanType.SCHEDULED);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'scan',0)",
                session, ACTOR.id());
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.bindInitialRun(scanId, ACTOR.id(), session, origin, "test", java.util.Map.of("host", 7L));
            if (occurrence != null) bindOccurrence();
        });
        turns.onRunStarted(session, ACTOR.id(), origin, null, null, true);
    }

    private String createQuestionWait(String run, String ref, LocalDateTime deadline) {
        var payload = QuestionWaitFixture.ask("call");
        return waits.createWaiting(session, ACTOR.id(), run, "MAIN", "QUESTION", ref, "call",
                "askUser", payload, "fp", deadline);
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
        var invocation = ApprovalWaitFixture.bind(jdbc, task, ACTOR.id(), session, run);
        waits.createWaiting(session, ACTOR.id(), run, "MAIN", "RISK_CONFIRMATION", task, "call",
                "executeScript", ApprovalWaitFixture.payload("call", invocation), "fp", null);
        return task;
    }

    private String waitForApproval(String run) {
        String task = createApproval(run);
        publishWaiting(run);
        return task;
    }

    private HostSecurityScan scan() { return scans.findById(scanId).orElseThrow(); }
    private AiScheduleOccurrenceService.Occurrence history() { return occurrences.list(5L, 1).get(0); }

    @ParameterizedTest
    @ValueSource(strings = {"replacement", "duplicate", "actor", "active", "occurrence", "reservation", "settled"})
    void frozenInvestigationSurvivesSettlementButCannotAdoptAnotherRecord(String change) throws Exception {
        start();
        var json = new ObjectMapper();
        var original = ChatSessionLinks.read(jdbc, session);
        var frozen = json.readValue(json.writeValueAsBytes(original), ChatSessionLinks.class);
        assertThat(frozen.investigation()).isTrue();
        assertThat(frozen.requireCurrent(jdbc, session)).isEqualTo(original);
        switch (change) {
            case "replacement", "duplicate" -> {
                if (change.equals("replacement")) {
                    jdbc.update("UPDATE host_security_scan SET ai_session_id=?,active_session_id=NULL WHERE id=?",
                            "old-" + session, scanId);
                }
                jdbc.update("""
                        INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,
                            ai_run_id,ai_turn_id,submission_key_digest,request_digest,status,request_snapshot_json,
                            scheduled_task_id,occurrence_id)
                        SELECT scan_type,actor_user_id,?,?,ai_run_id,ai_turn_id,?,request_digest,status,
                            request_snapshot_json,scheduled_task_id,occurrence_id FROM host_security_scan WHERE id=?
                        """, session, change.equals("replacement") ? session : null, UUID.randomUUID().toString(), scanId);
            }
            case "actor" -> jdbc.update("UPDATE host_security_scan SET actor_user_id=8 WHERE id=?", scanId);
            case "active" -> jdbc.update("UPDATE host_security_scan SET ai_session_id='other' WHERE id=?", scanId);
            case "occurrence" -> jdbc.update("UPDATE host_security_scan SET occurrence_id='other' WHERE id=?", scanId);
            case "reservation" -> jdbc.update("""
                    INSERT INTO ai_chat_scan_action(action_id,actor_id,submission_digest,step_key,session_id,turn_id,
                        message_id,input_digest,targets_json,investigation_session_id,scan_id)
                    VALUES(?,42,?,'step','source','turn',1,'digest','[]',?,?)
                    """, origin, origin, session, scanId + 1000);
            case "settled" -> {
                jdbc.update("""
                        UPDATE host_security_scan SET status='COMPLETED',active_session_id=NULL,
                            active_schedule_key=NULL,finished_at=NOW() WHERE id=?
                        """, scanId);
                assertThat(frozen.requireCurrent(jdbc, session)).isEqualTo(original);
                return;
            }
            default -> throw new AssertionError(change);
        }
        assertThatThrownBy(() -> frozen.requireCurrent(jdbc, session)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(dispatcher);
    }

    private ChatTurnService.Turn admit(AiChatContinuationService.Row claim, String successor) {
        return new TransactionTemplate(transactions).execute(tx -> {
            assertThat(waits.bindSuccessor(claim, successor)).isTrue();
            return turns.registerResume(claim, successor, null, null);
        });
    }

    private String suspendedQuestion(JdbcChatRunStore store, ChatSessionLinks saved) {
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content) VALUES(?,'user','scan')", session);
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id)
                SELECT session_id,?,?,?,'DIRECT',id FROM ai_chat_message WHERE session_id=?
                """, origin, ACTOR.id(), occurrence == null ? "SCAN_MANUAL" : "SCAN_TIMER", session);
        store.save(new ChatRunRecord(new AiChatRuns.Snapshot(origin, session, "WAITING_INPUT",
                1, 0, "", false, List.of(), "PERSISTENT"), true));
        var state = new ContinuationPayload.TurnState(false, null, null, false, null, false, false, null,
                false, null, saved);
        var payload = QuestionWaitFixture.payload("call", "askUser", "ip", state, null, "");
        var fingerprint = waits.fingerprintParts(payload.toolContext(session, ACTOR.id()), "expert", null,
                List.of(), "provider", "model");
        var deadline = StorageTime.now().plusMinutes(10).withNano(0);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                    state,request_version,requested_by,expires_at)
                VALUES(?,?,?,'ASK','Continue?','{}','PENDING',1,?,?)
                """, "q-" + origin, session, origin, ACTOR.id(), deadline);
        String id = waits.createWaitingWithFingerprint(session, ACTOR.id(), origin, "MAIN", "QUESTION",
                "q-" + origin, "call", "askUser", payload, fingerprint, deadline);
        publishWaiting(origin);
        return id;
    }

    private void replaceOwner() {
        String turn = scan().getAiTurnId();
        jdbc.update("""
                UPDATE host_security_scan SET ai_session_id=?,active_session_id=NULL,active_schedule_key=NULL,
                    ai_run_id=NULL,ai_turn_id=NULL WHERE id=?
                """, "old-" + session, scanId);
        jdbc.update("""
                INSERT INTO host_security_scan(scan_type,actor_user_id,ai_session_id,active_session_id,
                    ai_run_id,ai_turn_id,submission_key_digest,request_digest,status,request_snapshot_json,
                    scheduled_task_id,occurrence_id,definition_snapshot_json,active_schedule_key)
                SELECT scan_type,actor_user_id,?,?,?,?,?,request_digest,status,request_snapshot_json,
                    scheduled_task_id,occurrence_id,definition_snapshot_json,? FROM host_security_scan WHERE id=?
                """, session, session, origin, turn, UUID.randomUUID().toString(), session, scanId);
        jdbc.update("UPDATE ai_schedule_occurrence SET scan_id=? WHERE id=?",
                scans.findByActiveSessionId(session).orElseThrow().getId(), occurrence);
    }

    private AiChatService realResume(AiChatRuns registry, OrchestratorEngine engine) throws Exception {
        var dependencies = new HashMap<Class<?>, Object>(Map.of(AiChatRuns.class, registry,
                SessionMutationLease.class, new SessionMutationLease(), OrchestratorEngine.class, engine,
                AiSessionAccess.class, new AiSessionAccess(sessions, users, null, scans),
                AuditLogService.class, audit, HostSecurityScanService.class, service, JdbcTemplate.class, jdbc,
                SensitiveDataFilter.class, filter));
        var constructor = AiChatService.class.getDeclaredConstructors()[0];
        var args = new Object[constructor.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            args[i] = dependencies.computeIfAbsent(constructor.getParameterTypes()[i], type -> mock(type));
        }
        var entry = (AiChatService) constructor.newInstance(args);
        ReflectionTestUtils.setField(entry, "liteUsers", users);
        ReflectionTestUtils.setField(entry, "continuations", waits);
        // Drop the RUNNING event to expose anything that depends on a post-commit projection.
        ReflectionTestUtils.setField(entry, "chatTurns", new ChatTurnService(jdbc, transactions, ignored -> {}));
        return entry;
    }

    @ParameterizedTest
    @ValueSource(strings = {"scheduled", "manual", "boolean", "legacy", "replacement", "otherTurn",
            "beforeBind", "wrongOccurrence", "rollback", "afterBind", "afterOccurrence", "staleRace"})
    void successorOwnsTheOriginalInvestigationBeforeScheduling(String fault) throws Exception {
        create("manual".equals(fault) ? HostSecurityScanType.MANUAL : HostSecurityScanType.SCHEDULED);
        start();
        var frozen = ChatSessionLinks.read(jdbc, session);
        String originalTurn = turns.current(session).id();
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), transactions) {
            @Override public boolean admit(ChatRunRecord record, BooleanSupplier register) {
                if ("beforeBind".equals(fault)) {
                    jdbc.update("UPDATE host_security_scan SET ai_run_id='different' WHERE id=?", scanId);
                }
                return super.admit(record, () -> {
                    boolean admitted = register.getAsBoolean();
                    if ("rollback".equals(fault)) {
                        assertThat(admitted).isTrue();
                        assertThat(history().runId()).isEqualTo(record.snapshot().runId());
                        assertThat(scan().getAiRunId()).isEqualTo(record.snapshot().runId());
                        throw new IllegalStateException("abort handoff");
                    }
                    return admitted;
                });
            }
        };
        var wait = suspendedQuestion(store, switch (fault) {
            case "boolean" -> new ChatSessionLinks(null, null, true);
            case "legacy" -> null;
            default -> frozen;
        });
        var owner = new AiSessionAccess(sessions, users, null, scans);
        when(access.lockDecisionTurn(session, origin, ACTOR.id())).thenAnswer(call ->
                owner.lockDecisionTurn(session, origin, ACTOR.id()));
        questions.answer("q-" + origin, new AiChatQuestionService.AnswerRequest("REJECT", null, null, 1), ACTOR.id(), "ip");
        assertThat(waits.find(wait).state()).isEqualTo("RESUMING");
        switch (fault) {
            case "replacement" -> replaceOwner();
            case "otherTurn" -> jdbc.update("UPDATE host_security_scan SET ai_turn_id='other' WHERE id=?", scanId);
            case "wrongOccurrence" -> jdbc.update("UPDATE ai_schedule_occurrence SET scan_id=? WHERE id=?",
                    scanId + 10000, occurrence);
        }
        var scheduled = new AtomicReference<Runnable>();
        var registry = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) { assertThat(scheduled.compareAndSet(null, task)).isTrue(); }
        };
        registry.setContinuations(waits);
        var engine = mock(OrchestratorEngine.class);
        when(engine.process(any(), any())).thenReturn(Flux.just(AgentEvent.done(session)));
        if ("staleRace".equals(fault)) {
            when(engine.filteredToolNames(any(), anyBoolean(), anyString())).thenAnswer(call -> {
                replaceOwner();
                throw new BusinessException(409, "SCOPE_CHANGED");
            });
        }
        try {
            var entry = realResume(registry, engine);
            if (List.of("replacement", "otherTurn", "beforeBind", "wrongOccurrence", "rollback", "staleRace").contains(fault)) {
                var failed = assertThatThrownBy(() -> entry.resumeChatRun(wait));
                if ("rollback".equals(fault)) failed.isInstanceOf(IllegalStateException.class).hasMessage("abort handoff");
                else failed.isInstanceOf(BusinessException.class);
                assertThat(waits.find(wait).state()).isEqualTo("READY");
                assertThat(waits.find(wait).successorRunId()).isNull();
                assertThat(turns.current(session).activeRunId()).isEqualTo(origin);
                assertThat(turns.attempts(originalTurn)).hasSize(1);
                assertThat(history().runId()).isEqualTo(origin);
                assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=?",
                        String.class, session)).containsExactly(origin);
                assertThat(scheduled.get()).isNull();
                verify(engine, never()).process(any(), any());
                return;
            }
            String successor = entry.resumeChatRun(wait);
            assertThat(successor).isNotBlank();
            assertThat(waits.find(wait).successorRunId()).isEqualTo(successor);
            assertThat(turns.current(session).activeRunId()).isEqualTo(successor);
            assertThat(scan().getAiTurnId()).isEqualTo(originalTurn);
            assertThat(scan().getAiRunId()).isEqualTo(successor);
            assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
            assertThat(targets.findByScanId(scanId).get(0).getState().name()).isEqualTo("RUNNING");
            if (occurrence != null) {
                assertThat(history().runId()).isEqualTo(successor);
                assertThat(history().state()).isEqualTo("SENT");
            }
            if ("afterBind".equals(fault)) jdbc.update("UPDATE host_security_scan SET ai_run_id=? WHERE id=?", origin, scanId);
            if ("afterOccurrence".equals(fault)) jdbc.update("UPDATE ai_schedule_occurrence SET run_id=? WHERE id=?", origin, occurrence);
            scheduled.get().run();
            if ("afterBind".equals(fault) || "afterOccurrence".equals(fault)) {
                verify(engine, never()).process(any(), any());
                assertThat(store.find(successor).orElseThrow().snapshot().status()).isEqualTo("FAILED");
                if ("afterOccurrence".equals(fault)) {
                    publisher.publishEvent(new ChatRunEndedEvent(session, successor, "FAILED", false, false));
                    assertThat(history().runId()).isEqualTo(origin);
                    assertThat(history().state()).isEqualTo("SENT");
                    assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
                }
            } else {
                verify(engine).process(argThat((OrchestratorRequest r) -> frozen.equals(r.getToolContext().links())), any());
            }
        } finally {
            registry.shutdownFlushWorkers();
        }
    }

    @Test
    void rejectedSubscriptionAfterAnswerClosesTheCommittedSuccessorInsideTheResumer() throws Exception {
        start();
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), transactions);
        var wait = suspendedQuestion(store, ChatSessionLinks.read(jdbc, session));
        var owner = new AiSessionAccess(sessions, users, null, scans);
        when(access.lockDecisionTurn(session, origin, ACTOR.id())).thenAnswer(call ->
                owner.lockDecisionTurn(session, origin, ACTOR.id()));
        var engine = mock(OrchestratorEngine.class);
        var registry = new AiChatRuns(store) {
            @Override void scheduleSubscription(Runnable task) {
                throw new java.util.concurrent.RejectedExecutionException();
            }
        };
        registry.setContinuations(waits);
        registry.setEventPublisher(publisher);
        try {
            var entry = realResume(registry, engine);
            when(chat.resumeChatRun(any(AiChatContinuationService.Row.class))).thenAnswer(call ->
                    entry.resumeChatRun(call.<AiChatContinuationService.Row>getArgument(0)));
            questions.answer("q-" + origin, new AiChatQuestionService.AnswerRequest("REJECT", null, null, 1),
                    ACTOR.id(), "ip");
            String successor = waits.find(wait).successorRunId();
            assertThat(successor).isNotBlank().isNotEqualTo(origin);
            assertThat(store.find(successor).orElseThrow().snapshot().status()).isEqualTo("INTERRUPTED");
            assertThat(turns.current(session).status()).isEqualTo("FAILED");
            assertThat(scan().getAiRunId()).isEqualTo(successor);
            assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.FAILED);
            assertThat(scan().getActiveSessionId()).isNull();
            assertThat(history().runId()).isEqualTo(successor);
            assertThat(history().state()).isEqualTo("FAILED");
            assertThat(resumer.tryResume(wait)).isNull();
            verify(chat).resumeChatRun(any(AiChatContinuationService.Row.class));
            verify(engine, never()).process(any(), any());
        } finally {
            registry.shutdownFlushWorkers();
        }
    }

    @Test
    void matchingRunAndTurnDoNotAuthorizeAReplacementInvestigationDecision() {
        start();
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), transactions);
        var wait = waits.find(suspendedQuestion(store, ChatSessionLinks.read(jdbc, session)));
        var owner = new AiSessionAccess(sessions, users, null, scans);
        Runnable decide = () -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var turn = owner.lockDecisionTurn(session, origin, ACTOR.id());
            waits.requireDecisionAttempt(turn, waits.lockedByWaitRef(wait.waitRef()), ACTOR.id());
        });
        decide.run();
        replaceOwner();
        assertThatThrownBy(decide::run).isInstanceOf(BusinessException.class);
        assertThat(waits.find(wait.id()).state()).isEqualTo("WAITING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"slotOwner", "slotVersion", "manualReceipt", "legacyReceipt", "waitingEvent",
            "triggerActor", "triggerMissing"})
    void businessEvidenceIsRequiredBeforeAcceptingADecisionOrChangingTheOccurrence(String change) {
        boolean manual = List.of("manualReceipt", "legacyReceipt").contains(change);
        create(manual ? HostSecurityScanType.MANUAL : HostSecurityScanType.SCHEDULED);
        start();
        if ("waitingEvent".equals(change)) {
            createApproval(origin);
            jdbc.update("UPDATE ai_schedule_occurrence SET run_id='other' WHERE id=?", occurrence);
            publisher.publishEvent(new ChatRunEndedEvent(session, origin, "WAITING_INPUT", false, true));
            assertThat(history().runId()).isEqualTo("other");
            assertThat(scan().getStatus()).isEqualTo(HostSecurityScanStatus.RUNNING);
            return;
        }
        var store = new JdbcChatRunStore(new ChatRunRepository(jdbc), new ObjectMapper(), transactions);
        var links = manual ? new ChatSessionLinks(null, null, true) : ChatSessionLinks.read(jdbc, session);
        var wait = waits.find(suspendedQuestion(store, links));
        var owner = new AiSessionAccess(sessions, users, null, scans);
        when(access.lockDecisionTurn(session, origin, ACTOR.id())).thenAnswer(call ->
                owner.lockDecisionTurn(session, origin, ACTOR.id()));
        if (manual) {
            long recorded = "legacyReceipt".equals(change) ? scanId : Long.MAX_VALUE - scanId;
            String key = HostSecurityScanService.manualStartKey(recorded);
            jdbc.update("""
                    INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state,session_id,run_id)
                    VALUES(?,?,'digest','ASSOCIATED',?,?)
                    """, ACTOR.id(), AiChatSubmissionService.digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    session, origin);
        } else if ("slotOwner".equals(change)) {
            jdbc.update("UPDATE ai_schedule_occurrence SET scan_id=? WHERE id=?", scanId + 1, occurrence);
        } else if ("triggerActor".equals(change)) {
            jdbc.update("UPDATE ai_schedule_occurrence SET requested_by=? WHERE id=?", ACTOR.id(), occurrence);
        } else if ("triggerMissing".equals(change)) {
            jdbc.update("UPDATE ai_schedule_occurrence SET trigger_kind=NULL WHERE id=?", occurrence);
        } else {
            jdbc.update("UPDATE ai_schedule_occurrence SET definition_version=2 WHERE id=?", occurrence);
        }
        Runnable decide = () -> questions.answer(wait.waitRef(),
                new AiChatQuestionService.AnswerRequest("REJECT", null, null, 1), ACTOR.id(), "ip");
        if ("legacyReceipt".equals(change)) {
            decide.run();
            assertThat(waits.find(wait.id()).state()).isEqualTo("RESUMING");
        } else {
            assertThatThrownBy(decide::run).isInstanceOf(BusinessException.class);
            assertThat(waits.find(wait.id()).state()).isEqualTo("WAITING");
            assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, wait.waitRef()))
                    .isEqualTo("PENDING");
            verify(chat, never()).resumeChatRun(any(AiChatContinuationService.Row.class));
        }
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
            assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> bindOccurrence()))
                    .isInstanceOf(IllegalStateException.class);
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
        LocalDateTime deadline = StorageTime.now().plusMinutes(10).withNano(0);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,question_text,schema_json,
                    state,request_version,requested_by,expires_at)
                VALUES('question',?,?,'ASK','Continue?','{}','PENDING',1,?,?)
                """, session, origin, ACTOR.id(), deadline);
        String id = createQuestionWait(origin, "question", deadline);
        publishWaiting(origin);
        // Advance the two linked deadlines together only after a valid ASK has been published.
        LocalDateTime past = deadline.minusDays(1);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            assertThat(jdbc.update("UPDATE ai_chat_question SET expires_at=? WHERE id='question' AND session_id=?",
                    past, session)).isOne();
            assertThat(jdbc.update("UPDATE ai_chat_continuation SET expires_at=? WHERE id=?", past, id)).isOne();
        });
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
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='question'", String.class))
                .isEqualTo("EXPIRED");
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
