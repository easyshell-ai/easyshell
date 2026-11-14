package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionCommands.ModelResult;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.*;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** Latest Flyway guards and actual JPA transactions; local catalogue only, no model/provider adapter. */
class TeamConsultationFlywayJpaTest {
    private static final long INPUT_TOKENS = 100, OUTPUT_TOKENS = 100, ENVELOPE = 200;
    private static final Usage USAGE = new Usage(100, 20, true);
    private static final WorkRef ROOT = new WorkRef("consult-session", "consult-topic",
            UUID.nameUUIDFromBytes("team-root:consult-session:consult-reception".getBytes(StandardCharsets.UTF_8)).toString());
    private static final String COORDINATOR = "coordinator", RESOURCE = "resource", SAFETY = "safety";
    private final TickingClock clock = new TickingClock();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private SessionFactory factory;
    private EntityManager em;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private DefaultTeamConsultationService service;
    private ConsultationRuntimeInputs runtime;
    private JpaConsultationInputStore inputStore;
    private TeamConsultationPorts.Transcript consultationTranscript;
    private GuardedInputs guardedInputs;
    private long sourceMessageId;
    private boolean policyRejectsBudget;
    private TeamBudgetMode budgetMode=TeamBudgetMode.STRICT;
    private boolean invalidEnvelope;

    @BeforeEach void setup(TestInfo testInfo) {
        String method = testInfo.getTestMethod().orElseThrow().getName();
        if(method.startsWith("actualUsage")) budgetMode=TeamBudgetMode.ACTUAL_USAGE;
        String sessionZone = method.endsWith("Plus09") ? "+09:00" : method.endsWith("Minus07") ? "-07:00" : "UTC";
        var source = new DriverManagerDataSource("jdbc:h2:mem:consult_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;TIME ZONE=" + sessionZone, "sa", "");
        // No target version, schema patching, trigger removal or guard bypass.
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        var databaseNow = jdbc.queryForObject("SELECT CAST(FORMATDATETIME(CURRENT_TIMESTAMP,'yyyy-MM-dd HH:mm:ss.SSSSSS','en','UTC') AS TIMESTAMP(6))",
                (row, index) -> row.getObject(1, LocalDateTime.class));
        assertNotNull(databaseNow);
        assertTrue(Duration.between(LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC), databaseNow).abs().compareTo(Duration.ofSeconds(30)) < 0,
                "Installed guard UTC expression must match UTC regardless of H2 session time zone");
        assertEquals((long) (ZoneId.of(sessionZone).getRules().getOffset(Instant.now()).getTotalSeconds() / 3600),
                scalar("SELECT EXTRACT(TIMEZONE_HOUR FROM CURRENT_TIMESTAMP)"));
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','consult-user','synthetic-fixture')");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,runtime_mode) VALUES(?,1,'consultation',0,'CONSULTATION_V1')", ROOT.sessionId());
        var registrations = List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security());
        var participants = List.of(COORDINATOR, RESOURCE, SAFETY);
        for (int n = 0; n < registrations.size(); n++) {
            var r = registrations.get(n);
            jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES(?,'PROFESSIONAL',?,?,'ACTIVE',?,CURRENT_TIMESTAMP)",
                    r.identityId(), r.registrationKey(), r.templateRef(), participants.get(n));
            jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES(?,?,'AGENT',?,'PROFESSIONAL',?,?,'ACTIVE',?,CURRENT_TIMESTAMP)",
                    participants.get(n), ROOT.sessionId(), r.identityId(), r.templateRef(), n == 0 ? "COORDINATOR" : "EXPERT", participants.get(n));
        }
        jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES(?,?,'topic',?,'OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                ROOT.topicId(), ROOT.sessionId(), COORDINATOR);
        jdbc.update("UPDATE ai_chat_session SET coordinator_participant_id=?,team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP WHERE id=?", COORDINATOR, ROOT.sessionId());
        jdbc.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('consult-reception',?,1,'SEND_MESSAGE','idempotency',1,'source-request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00')", ROOT.sessionId());

        var configuration = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class,
                AiTeamParticipant.class, AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class,
                AiTeamMessageMention.class, AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class,
                AiTeamModelInput.class)) configuration.addAnnotatedClass(type);
        configuration.getProperties().put("hibernate.connection.datasource", source);
        configuration.setProperty("hibernate.hbm2ddl.auto", "none");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        var manager = new JpaTransactionManager(factory);
        manager.setJpaDialect(new HibernateJpaDialect());
        tx = new TransactionTemplate(manager);
        em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var repositories = new JpaRepositoryFactory(em);
        var users = new LiteUserAccess(repositories.getRepository(UserRepository.class));
        var filter = new SensitiveDataFilter();
        var appender = new DefaultTeamTranscriptAppender(em, users, filter, json, new TeamFeaturePolicy(true));
        consultationTranscript = new TeamConsultationTranscript(em, appender);
        var runtimePolicy = new ConsultationRuntimePolicy(() -> true, true);
        inputStore = new JpaConsultationInputStore(em);
        runtime = new ConsultationRuntimeInputs(runtimePolicy, new LocalCatalog(),
                new JpaConsultationCaptureAuthority(em, inputStore, runtimePolicy, users, new TeamCoordinatorDecisionParser(), clock),
                inputStore, filter, json, clock,
                new TeamRuntimePolicy.Options(true, true, 100_000, 8_000, 1_000, Duration.ofMinutes(5), budgetMode), manager);
        guardedInputs = new GuardedInputs();
        service = new DefaultTeamConsultationService(em, repositories.getRepository(AiChatSessionRepository.class),
                repositories.getRepository(AiTeamWorkItemRepository.class), repositories.getRepository(AiTeamRunRepository.class),
                repositories.getRepository(AiTeamCallRepository.class), repositories.getRepository(AiTeamModelInputRepository.class),
                new FixturePolicy(), guardedInputs, consultationTranscript, appender,
                new TeamExecutionLifecycleEvents(appender), users, json, clock, manager);
        assertEquals(3L, count("ai_team_identity"));
        assertEquals(3L, scalar("SELECT count(*) FROM ai_team_participant WHERE kind='AGENT' AND state='ACTIVE' AND resource_agent_id IS NULL"));
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    @Test void actualUsageConsultationCompletesWithZeroReservationsAndFullUncappedAccounting() {
        var planning=planning(1);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        assertEquals(0L,planning.reservation().tokens());
        assertEquals(TeamBudgetMode.ACTUAL_USAGE,planning.budgetMode());
        assertEquals(3L,scalar("SELECT count(*) FROM ai_team_work_item WHERE budget_mode='ACTUAL_USAGE'"));
        assertEquals(0L,scalar("SELECT sum(reserved_tokens) FROM ai_team_work_item"));
        expert(batch,batch.resource(),planning,answer("Capacity available"));
        expert(batch,batch.safety(),planning,answer("Safe"));
        var summary=summaryPermit(advance(batch));
        assertEquals(ExecutionOutcome.COMPLETED,service.commitSummaryResult(result(summary,answer("Done"))).outcome());
        assertEquals(480L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(4L,scalar("SELECT consumed_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE error_reason='USAGE_EXCEEDS_RESERVATION'"));
        assertEquals(4L,scalar("SELECT count(*) FROM ai_team_model_input WHERE budget_mode='ACTUAL_USAGE' AND input_count_status='UNKNOWN' AND input_token_count IS NULL AND token_counter IS NULL AND max_input_tokens IS NULL"));
    }

    @Test void actualUsageCancellationReleasesZeroTokenSummaryAndUnadmittedExpertCallSlots() {
        var planning=planning(1);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        assertEquals(3L,scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        service.cancelTree(new CancelTree(ROOT,revision(ROOT),0,new UserCancellation(new Initiator("1","127.0.0.1"))));
        assertEquals(0L,scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT sum(reserved_tokens) FROM ai_team_work_item"));
        assertEquals(2L,scalar("SELECT count(*) FROM ai_team_work_item WHERE parent_settlement_state='SETTLED' AND parent_work_item_id=?",ROOT.workItemId()));
    }

    @Test void actualUsageUnknownExpertUsageStaysUnsettledUntilReconciled() {
        var planning=planning(1);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var permit=expertPermit(batch,batch.resource());
        service.commitExpertResult(expertCommand(batch,batch.resource(),planning,permit,new AnswerUnknownUsage("Capacity available")));
        assertEquals("UNKNOWN",text("SELECT usage_status FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals("RESERVED",text("SELECT settlement_state FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals("RESERVED",text("SELECT parent_settlement_state FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals(120L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        var reconcile=new ReconcileConsultationUsage(permit.call(),1,0,1,new Usage(200,30,true));
        service.reconcileUsage(reconcile);
        assertEquals(350L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(230L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals("REPORTED",text("SELECT usage_status FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals("SETTLED",text("SELECT parent_settlement_state FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE error_reason='USAGE_EXCEEDS_RESERVATION'"));
        assertThrows(TeamFailure.class,()->service.reconcileUsage(reconcile));
    }

    @Test void strictZeroEnvelopeRejectsAfterPersistingPlanningUsageAndReplaysFailure() {
        assertInvalidEnvelopeRetainsPlanningUsage();
    }

    @Test void actualUsagePositiveEnvelopeRejectsAfterPersistingPlanningUsageAndReplaysFailure() {
        assertInvalidEnvelopeRetainsPlanningUsage();
    }

    private void assertInvalidEnvelopeRetainsPlanningUsage() {
        var planning=planning(10_000); invalidEnvelope=true;
        var command=decision(planning,new Consult("Capacity?","Safety?"));
        var failure=assertInstanceOf(PlanningFailureResult.class,service.commitCoordinatorDecision(command));
        assertEquals("BUDGET_EXHAUSTED",failure.reason());
        assertEquals(120L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals("REPORTED",text("SELECT usage_status FROM ai_team_call WHERE id=?",planning.call().callId()));
        assertEquals(1L,count("ai_team_work_item"));
        assertEquals(failure,service.commitCoordinatorDecision(command));
    }

    @Test void consultUsesFourModelCallsTwoQuestionLedgersAndOriginalAdmissionThenFreshSummaryRun() {
        var planning = planning(10_000);
        var command = decision(planning, new Consult("Assess available capacity", "Assess operational safety"));
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(command));
        assertBatch(batch, planning);
        var afterCommit = footprint();
        assertEquals(batch, service.commitCoordinatorDecision(command));
        assertEquals(afterCommit, footprint());
        assertEquals(AdvanceStatus.WAITING, advance(batch).status());
        assertEquals(0, guardedInputs.summaries);

        var resource = expert(batch, batch.resource(), planning, answer("Capacity is sufficient"));
        var beforeRetry = footprint();
        assertThrows(TeamFailure.class, () -> service.commitExpertResult(resource));
        assertEquals(beforeRetry, footprint());
        assertEquals(AdvanceStatus.WAITING, advance(batch).status());
        expert(batch, batch.safety(), planning, answer("Proceed with a rollback plan"));
        var summary = advance(batch);
        assertEquals(AdvanceStatus.SUMMARY_QUEUED, summary.status());
        assertEquals(1, guardedInputs.summaries);
        assertEquals(2, summary.evidence().size());
        assertTrue(summary.evidence().stream().allMatch(e -> e.replyMessageId() != null && e.missingReason() == null));
        var afterAdvance = footprint();
        var replay = service.advanceRoot(new AdvanceRoot(ROOT, 0, 0, batch.decisionDigest()));
        assertEquals(AdvanceStatus.ALREADY_ADVANCED, replay.status());
        assertEquals(summary.summarySource(), replay.summarySource());
        assertEquals(afterAdvance, footprint());
        assertEquals(1, guardedInputs.summaries);

        var permit = summaryPermit(summary);
        assertNotEquals(planning.call().run().runId(), permit.call().run().runId());
        assertTrue(permit.lease().fence() > planning.lease().fence());
        assertEquals(2L, scalar("SELECT attempt FROM ai_team_run WHERE id=?", permit.call().run().runId()));
        assertEquals(ExecutionOutcome.COMPLETED, service.commitSummaryResult(result(permit, answer("Combined final answer"))).outcome());
        assertEquals("FINISHED", text("SELECT collaboration_stage FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(4L, scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='MODEL'"));
        assertEquals(2L, scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='CONSULTATION'"));
        assertEquals(4L, count("ai_team_model_input"));
        assertEquals(4L, scalar("SELECT consumed_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(0L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(0L, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertTranscript(batch, permit, 2);
    }

    @Test void directProducesOneModelCallOneCoordinatorResultAndNoChildrenOrSummary() {
        var permit = planning(10_000);
        var command = decision(permit, new Direct("Direct response"));
        var direct = assertInstanceOf(DirectResult.class, service.commitCoordinatorDecision(command));
        assertEquals(ExecutionOutcome.COMPLETED, direct.root().outcome());
        var beforeRetry = footprint();
        assertEquals(direct, service.commitCoordinatorDecision(command));
        assertEquals(beforeRetry, footprint());
        assertEquals(1L, count("ai_team_call"));
        assertEquals(1L, count("ai_team_work_item"));
        assertEquals(1L, count("ai_team_model_input"));
        assertEquals(0, guardedInputs.experts);
        assertEquals(0, guardedInputs.summaries);
        assertEquals(0L, count("ai_team_message_mention"));
        assertEquals(COORDINATOR, text("SELECT sender_participant_id FROM ai_chat_message WHERE id=?", Long.valueOf(direct.answerMessageId())));
        assertEquals(ProfessionalRegistration.IDENTITY_ID, text("SELECT sender_agent_identity_id FROM ai_chat_message WHERE id=?", Long.valueOf(direct.answerMessageId())));
        assertEquals("Direct response", text("SELECT content FROM ai_chat_message WHERE id=?", Long.valueOf(direct.answerMessageId())));
    }

    @Test void questionInsertSeesPersistedPrebuiltQueuedRunPointerUnderRealRelationGuard() {
        assertQuestionInsertStateChain();
    }

    @Test void questionInsertSeesPersistedPrebuiltQueuedRunPointerUnderRealRelationGuardPlus09() {
        assertQuestionInsertStateChain();
    }

    @Test void questionInsertSeesPersistedPrebuiltQueuedRunPointerUnderRealRelationGuardMinus07() {
        assertQuestionInsertStateChain();
    }

    private void assertQuestionInsertStateChain() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(
                decision(planning,new Consult("Capacity?","Safety?"))));
        for(var slot:List.of(batch.resource(),batch.safety())) {
            assertEquals(slot.runId(),text("SELECT active_run_id FROM ai_team_work_item WHERE id=?",slot.child().workItemId()));
            assertEquals("QUEUED",text("SELECT state FROM ai_team_run WHERE id=?",slot.runId()));
            assertEquals(1L,scalar("SELECT calls_admitted_total FROM ai_team_work_item WHERE id=?",slot.child().workItemId()));
            assertEquals(1L,scalar("SELECT count(*) FROM ai_team_call q JOIN ai_team_work_item w ON w.id=q.work_item_id JOIN ai_team_run r ON r.id=q.run_id WHERE q.id=? AND w.active_run_id=r.id AND r.state='QUEUED' AND q.call_kind='CONSULTATION'",slot.consultationCallId()));
        }
        assertEquals(3L,scalar("SELECT calls_admitted_total FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
    }

    @Test void unadmittedExpertPreparationFailureReleasesOnlyItsEnvelopeAndAllowsAdvance() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var slot=batch.resource();
        var lease=service.claim(new Claim(slot.child(),revision(slot.child()),"expert",Duration.ofMinutes(5))).orElseThrow();
        var before=scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId());
        var stale=new Lease(lease.run(),lease.ownerId(),lease.fence(),lease.workRevision()-1,lease.expiresAt());
        assertThrows(TeamFailure.class,()->service.failUnadmitted(stale,TeamConsultationService.PreparationFailure.PREPARATION_FAILED));
        assertEquals(before,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(ExecutionOutcome.FAILED,service.failUnadmitted(lease,TeamConsultationService.PreparationFailure.BUDGET_EXHAUSTED).outcome());
        assertEquals(before-ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals("BUDGET_EXHAUSTED",text("SELECT error_reason FROM ai_team_call WHERE id=?",slot.consultationCallId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE work_item_id=? AND call_kind='MODEL'",slot.child().workItemId()));
        assertThrows(TeamFailure.class,()->service.failUnadmitted(lease,TeamConsultationService.PreparationFailure.PREPARATION_FAILED));
        expert(batch,batch.safety(),planning,answer("Safe"));
        assertEquals(AdvanceStatus.SUMMARY_QUEUED,advance(batch).status());
    }

    @Test void admissionBudgetRejectionTerminatesUnadmittedExpertAtomically() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var slot=batch.resource();
        var lease=service.claim(new Claim(slot.child(),revision(slot.child()),"expert",Duration.ofMinutes(5))).orElseThrow();
        var snapshot=tx.execute(status -> runtime.verified(slot.child(),ModelPhase.EXPERT).snapshot());
        var before=scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId());
        var rejection=assertThrows(TeamFailure.class,()->service.admitCall(new AdmitCall(lease,snapshot.configDigest(),snapshot.id(),snapshot.inputDigest(),ENVELOPE+1,OUTPUT_TOKENS)));
        assertEquals("BUDGET_EXHAUSTED",rejection.getMessage());
        assertEquals("FAILED",text("SELECT outcome FROM ai_team_work_item WHERE id=?",slot.child().workItemId()));
        assertEquals("BUDGET_EXHAUSTED",text("SELECT error_reason FROM ai_team_call WHERE id=?",slot.consultationCallId()));
        assertEquals(before-ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE run_id=? AND call_kind='MODEL'",lease.run().runId()));
        assertThrows(TeamFailure.class,()->service.admitCall(new AdmitCall(lease,snapshot.configDigest(),snapshot.id(),snapshot.inputDigest(),ENVELOPE+1,OUTPUT_TOKENS)));
    }

    @Test void admittedExpertCannotBeReclassifiedAsUnsent() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var permit=expertPermit(batch,batch.resource());
        var before=footprint();
        assertThrows(TeamFailure.class,()->service.failUnadmitted(permit.lease(),TeamConsultationService.PreparationFailure.PREPARATION_FAILED));
        assertEquals(before,footprint());
    }

    @Test void unadmittedSummaryFailureReleasesSummaryReservation() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        expert(batch,batch.resource(),planning,answer("Capacity"));
        expert(batch,batch.safety(),planning,answer("Safe"));
        var summary=advance(batch);
        var lease=service.claim(new Claim(ROOT,summary.root().revision(),"summary",Duration.ofMinutes(5))).orElseThrow();
        assertEquals(ExecutionOutcome.FAILED,service.failUnadmitted(lease,TeamConsultationService.PreparationFailure.PREPARATION_FAILED).outcome());
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE model_phase='SUMMARY'"));
    }

    @Test void systemDeadlineCancelsQueuedExpertsWithoutFabricatingProviderUnknown() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        clock.advance(Duration.ofMinutes(11));
        var outcome=service.expireOrCancel(new SystemExpiration(ROOT,revision(ROOT),0,ExpirationReason.DEADLINE_EXCEEDED,null));
        assertEquals(ExecutionOutcome.FAILED,outcome.outcome());
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(2L,scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='CONSULTATION' AND status='CANCELLED'"));
        assertEquals(2L,scalar("SELECT count(*) FROM ai_team_work_item WHERE parent_work_item_id=? AND outcome='CANCELLED'",ROOT.workItemId()));
        assertTrue(scalar("SELECT count(*) FROM ai_team_event WHERE actor_kind='SYSTEM'")>0);
    }

    @Test void expiredExpertLeaseRetainsOnlyItsPossibleProviderConsumption() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var expert=expertPermit(batch,batch.resource());
        var before=footprint();
        assertThrows(TeamFailure.class,()->service.expireOrCancel(new SystemExpiration(ROOT,revision(ROOT),0,ExpirationReason.LEASE_EXPIRED,expert.lease())));
        assertEquals(before,footprint());
        clock.advance(Duration.ofMinutes(6));
        var outcome=service.expireOrCancel(new SystemExpiration(ROOT,revision(ROOT),0,ExpirationReason.LEASE_EXPIRED,expert.lease()));
        assertEquals(ExecutionOutcome.UNKNOWN,outcome.outcome());
        assertEquals("UNKNOWN",text("SELECT status FROM ai_team_call WHERE id=?",expert.call().callId()));
        assertEquals(ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals("CANCELLED",text("SELECT status FROM ai_team_call WHERE id=?",batch.resource().consultationCallId()));
        assertEquals(0L,scalar("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REPLY'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"queued-cancel", "queued-deadline", "claimed-cancel", "claimed-deadline", "claimed-lease"})
    void terminatingBeforeSummaryAdmissionReleasesUnusedSummaryReservation(String scenario) {
        var planning = planning(10_000);
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                decision(planning, new Consult("Capacity?", "Safety?"))));
        expert(batch, batch.resource(), planning, answer("Capacity verified"));
        expert(batch, batch.safety(), planning, answer("Safety verified"));
        var summary = advance(batch);
        assertEquals(AdvanceStatus.SUMMARY_QUEUED, summary.status());
        Lease summaryLease = scenario.startsWith("claimed")
                ? service.claim(new Claim(ROOT, summary.root().revision(), "unused-summary-worker", Duration.ofMinutes(5))).orElseThrow()
                : null;
        assertEquals(ENVELOPE, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(1L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(0L, scalar("SELECT count(*) FROM ai_team_call WHERE model_phase='SUMMARY'"));
        long consumed = scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        WorkView terminal;
        if (scenario.endsWith("cancel")) {
            terminal = service.cancelTree(new CancelTree(ROOT, revision(ROOT), 0,
                    new UserCancellation(new Initiator("1", "127.0.0.1"))));
        } else {
            boolean leaseExpired = scenario.endsWith("lease");
            clock.advance(Duration.ofMinutes(leaseExpired ? 6 : 11));
            terminal = service.expireOrCancel(new SystemExpiration(ROOT, revision(ROOT), 0,
                    leaseExpired ? ExpirationReason.LEASE_EXPIRED : ExpirationReason.DEADLINE_EXCEEDED,
                    leaseExpired ? summaryLease : null));
        }
        assertEquals(scenario.endsWith("cancel") ? ExecutionOutcome.CANCELLED : ExecutionOutcome.FAILED, terminal.outcome());
        assertEquals(0L, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(0L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(consumed, scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(3L, scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='MODEL'"));
        assertEquals(2L, scalar("SELECT count(*) FROM ai_team_work_item WHERE parent_work_item_id=? AND outcome='COMPLETED'", ROOT.workItemId()));
        if (summaryLease != null) {
            assertEquals("FINISHED", text("SELECT state FROM ai_team_run WHERE id=?", summaryLease.run().runId()));
            assertEquals(terminal.outcome().name(), text("SELECT outcome FROM ai_team_run WHERE id=?", summaryLease.run().runId()));
        }
        var beforeRetry = footprint();
        assertEquals(terminal, service.cancelTree(new CancelTree(ROOT, terminal.revision(), 1,
                new UserCancellation(new Initiator("1", "127.0.0.1")))));
        assertEquals(beforeRetry, footprint());
    }

    @Test void cancellingRunningExpertPublishesRootUnknownMatchingPersistedOutcome() throws Exception {
        var planning = planning(10_000);
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                decision(planning, new Consult("Capacity?", "Safety?"))));
        var expert = expertPermit(batch, batch.resource());
        long beforeEvents = scalar("SELECT last_event_seq FROM ai_chat_session WHERE id=?", ROOT.sessionId());
        var terminal = service.cancelTree(new CancelTree(ROOT, revision(ROOT), 0,
                new UserCancellation(new Initiator("1", "127.0.0.1"))));
        assertEquals(ExecutionOutcome.UNKNOWN, terminal.outcome());
        assertEquals("UNKNOWN", text("SELECT outcome FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals("UNKNOWN", text("SELECT outcome FROM ai_team_work_item WHERE id=?", batch.resource().child().workItemId()));
        assertEquals("UNKNOWN", text("SELECT outcome FROM ai_team_run WHERE id=?", expert.call().run().runId()));
        assertEquals("UNKNOWN", text("SELECT status FROM ai_team_call WHERE id=?", expert.call().callId()));
        assertEquals("CANCELLED", text("SELECT status FROM ai_team_call WHERE id=?", batch.resource().consultationCallId()));
        var callPayloads = jdbc.queryForList("SELECT payload_json FROM ai_team_event WHERE session_id=? AND seq>? AND type='call.changed' ORDER BY seq",
                String.class, ROOT.sessionId(), beforeEvents);
        for (String callId : List.of(expert.call().callId(), batch.resource().consultationCallId())) {
            int terminalEvents = 0;
            for (String payload : callPayloads) {
                var event = json.readTree(payload);
                if (!callId.equals(event.path("callId").asText())) continue;
                terminalEvents++;
                assertEquals(text("SELECT status FROM ai_team_call WHERE id=?", callId), event.path("status").asText());
                assertEquals(scalar("SELECT revision FROM ai_team_call WHERE id=?", callId), event.path("revision").asLong());
                assertEquals(text("SELECT work_item_id FROM ai_team_call WHERE id=?", callId), event.path("workItemId").asText());
                assertEquals(text("SELECT run_id FROM ai_team_call WHERE id=?", callId), event.path("runId").asText());
            }
            assertTrue(terminalEvents >= 1, "Cancellation must publish a terminal call.changed for " + callId);
        }
        assertTrue(scalar("SELECT count(*) FROM ai_team_event WHERE session_id=? AND seq>? AND actor_kind='USER' AND actor_user_id=1",
                ROOT.sessionId(), beforeEvents) > 0);
        assertEquals(0L, scalar("SELECT count(*) FROM ai_team_event WHERE session_id=? AND seq>? AND (actor_kind<>'USER' OR actor_user_id IS NULL OR actor_user_id<>1)",
                ROOT.sessionId(), beforeEvents));
        var payloads = jdbc.queryForList("SELECT payload_json FROM ai_team_event WHERE seq>? AND type='work_item.changed' ORDER BY seq", String.class, beforeEvents);
        int rootEvents = 0;
        for (var payload : payloads) {
            var event = json.readTree(payload);
            if (!ROOT.workItemId().equals(event.path("workItemId").asText())) continue;
            rootEvents++;
            assertEquals("FINISHED", event.path("state").asText());
            assertEquals("UNKNOWN", event.path("outcome").asText());
            assertEquals(text("SELECT active_run_id FROM ai_team_work_item WHERE id=?", ROOT.workItemId()),
                    event.path("activeRunId").isNull() ? null : event.path("activeRunId").asText());
        }
        assertEquals(1, rootEvents);
        String activeRootRun = text("SELECT active_run_id FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        if (activeRootRun != null) {
            assertEquals("FINISHED", text("SELECT state FROM ai_team_run WHERE id=?", activeRootRun));
            assertEquals("UNKNOWN", text("SELECT outcome FROM ai_team_run WHERE id=?", activeRootRun));
        }
        assertEquals(ENVELOPE, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(1L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        var beforeRepeat = footprint();
        assertEquals(terminal, service.cancelTree(new CancelTree(ROOT, terminal.revision(), 1,
                new UserCancellation(new Initiator("1", "127.0.0.1")))));
        assertEquals(beforeRepeat, footprint());
    }

    @Test void lateExpertUsageSettlesRootAndChildOnceWithoutRewritingAnswer() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var permit=expertPermit(batch,batch.resource());
        service.commitExpertResult(expertCommand(batch,batch.resource(),planning,permit,new AnswerUnknownUsage("Expert answer")));
        long rootConsumed=scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId());
        long rootReserved=scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId());
        long messages=count("ai_chat_message");
        var command=new ReconcileConsultationUsage(permit.call(),
                scalar("SELECT revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT usage_revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT settlement_revision FROM ai_team_call WHERE id=?",permit.call().callId()),new Usage(210,30,true));
        service.reconcileUsage(command);
        assertEquals(rootConsumed+240,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(rootReserved-ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(240L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals("SETTLED",text("SELECT parent_settlement_state FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        assertEquals(messages,count("ai_chat_message"));
        var settled=footprint(); assertThrows(TeamFailure.class,()->service.reconcileUsage(command)); assertEquals(settled,footprint());
        assertEquals("USAGE_EXCEEDS_RESERVATION",text("SELECT error_reason FROM ai_team_call WHERE id=?",permit.call().callId()));
        var safetyLease=service.claimExpert(new Claim(batch.safety().child(),revision(batch.safety().child()),"safety",Duration.ofMinutes(5)),0,
                new StageSource(ModelPhase.EXPERT,batch.safety().inputSnapshotId(),planning.call().callId(),batch.decisionDigest()));
        assertEquals("BUDGET_EXHAUSTED",assertThrows(TeamFailure.class,()->admit(safetyLease,ModelPhase.EXPERT)).getMessage());
        assertEquals("FINISHED",text("SELECT state FROM ai_team_work_item WHERE id=?",batch.safety().child().workItemId()));
        assertEquals("FAILED",text("SELECT status FROM ai_team_call WHERE id=?",batch.safety().consultationCallId()));
        assertEquals("SETTLED",text("SELECT parent_settlement_state FROM ai_team_work_item WHERE id=?",batch.safety().child().workItemId()));
        assertEquals(ENVELOPE,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
    }

    @Test void planningInsufficientEnvelopeStillSettlesReportedUsage() {
        var permit=planning(ENVELOPE+100);
        var command=decision(permit,new Consult("Capacity?","Safety?"));
        var failure=assertInstanceOf(PlanningFailureResult.class,service.commitCoordinatorDecision(command));
        assertEquals("BUDGET_EXHAUSTED",failure.reason());
        assertEquals(120L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals(120L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(1L,count("ai_team_work_item"));
        var before=footprint(); assertEquals(failure,service.commitCoordinatorDecision(command)); assertEquals(before,footprint());
    }

    @Test void planningPolicyBudgetRejectionStillSettlesReportedUsage() {
        var permit=planning(10_000);
        policyRejectsBudget=true;
        var command=decision(permit,new Consult("Capacity?","Safety?"));
        assertInstanceOf(PlanningFailureResult.class,service.commitCoordinatorDecision(command));
        assertEquals(120L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals(120L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(1L,count("ai_team_work_item"));
    }

    @Test void planningReplayAfterLateOverageAndLaterRootFailureRemainsConsultationBatch() {
        var permit=planning(10_000);
        var original=decision(permit,new Consult("Capacity?","Safety?"));
        var command=new CommitCoordinatorDecision(original.initialCall(),original.lease(),original.expectedCallRevision(),original.expectedRootRevision(),
                original.source(),original.decision(),new UnknownUsage());
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(command));
        service.reconcileUsage(new ReconcileConsultationUsage(permit.call(),scalar("SELECT revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT usage_revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT settlement_revision FROM ai_team_call WHERE id=?",permit.call().callId()),new Usage(201,0,true)));
        clock.advance(Duration.ofMinutes(11));
        service.expireOrCancel(new SystemExpiration(ROOT,revision(ROOT),0,ExpirationReason.DEADLINE_EXCEEDED,null));
        var replay=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(command));
        assertEquals(batch.resource(),replay.resource()); assertEquals(batch.safety(),replay.safety());
    }

    @Test void planningOverReservationPersistsUsageAndDoesNotCreateExpertsOnReplay() {
        var permit=planning(10_000);
        var original=decision(permit,new Consult("Capacity?","Safety?"));
        var command=new CommitCoordinatorDecision(original.initialCall(),original.lease(),original.expectedCallRevision(),original.expectedRootRevision(),
                original.source(),original.decision(),new ReportedUsage(new Usage(201,0,true)));
        var failure=assertInstanceOf(PlanningFailureResult.class,service.commitCoordinatorDecision(command));
        assertEquals("BUDGET_EXHAUSTED",failure.reason());
        assertEquals(201L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals(201L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals(1L,count("ai_team_work_item"));
        var before=footprint();
        assertEquals(failure,service.commitCoordinatorDecision(command));
        assertEquals(before,footprint());
    }

    @Test void expertOverReservationBlocksNewAdmissionsButNotAlreadyAdmittedSettlement() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        var first=expertPermit(batch,batch.resource());
        var second=expertPermit(batch,batch.safety());
        service.commitExpertResult(expertCommand(batch,batch.resource(),planning,first,new Answer("Resource",new Usage(201,0,true))));
        service.commitExpertResult(expertCommand(batch,batch.safety(),planning,second,answer("Safety")));
        assertEquals(201L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",first.call().callId()));
        assertEquals(201L,scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",batch.resource().child().workItemId()));
        var summary=advance(batch);
        var lease=service.claim(new Claim(ROOT,summary.root().revision(),"summary",Duration.ofMinutes(5))).orElseThrow();
        assertEquals("BUDGET_EXHAUSTED",assertThrows(TeamFailure.class,()->admit(lease,ModelPhase.SUMMARY)).getMessage());
        assertEquals(0L,scalar("SELECT count(*) FROM ai_team_call WHERE model_phase='SUMMARY'"));
        assertEquals("FINISHED",text("SELECT state FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
        assertEquals("FAILED",text("SELECT outcome FROM ai_team_run WHERE id=?",lease.run().runId()));
        assertEquals(0L,scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
    }

    @Test void equalReservationAllowsNextCallAndSummaryOverageIsRecorded() {
        var planning=planning(10_000);
        var batch=assertInstanceOf(ConsultationBatch.class,service.commitCoordinatorDecision(decision(planning,new Consult("Capacity?","Safety?"))));
        expert(batch,batch.resource(),planning,new Answer("Resource",new Usage(200,0,true)));
        expert(batch,batch.safety(),planning,answer("Safety"));
        var permit=summaryPermit(advance(batch));
        service.commitSummaryResult(result(permit,new Answer("Summary",new Usage(250,0,true))));
        assertEquals(250L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals("USAGE_EXCEEDS_RESERVATION",text("SELECT error_reason FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals(USAGE.inputTokens()+USAGE.outputTokens()+200+USAGE.inputTokens()+USAGE.outputTokens()+250,
                scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?",ROOT.workItemId()));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "PLANNING,MODEL_TRUNCATED,MODEL_TRUNCATED",
            "PLANNING,MODEL_EMPTY_RESPONSE,MODEL_EMPTY_RESPONSE",
            "PLANNING,provider-secret-arbitrary,MODEL_FAILED",
            "PLANNING,MODEL_TRUNCATED-provider-secret,MODEL_FAILED",
            "EXPERT,MODEL_TRUNCATED,MODEL_TRUNCATED",
            "EXPERT,MODEL_EMPTY_RESPONSE,MODEL_EMPTY_RESPONSE",
            "EXPERT,provider-secret-arbitrary,MODEL_FAILED",
            "EXPERT,MODEL_TRUNCATED-provider-secret,MODEL_FAILED",
            "SUMMARY,MODEL_TRUNCATED,MODEL_TRUNCATED",
            "SUMMARY,MODEL_EMPTY_RESPONSE,MODEL_EMPTY_RESPONSE",
            "SUMMARY,provider-secret-arbitrary,MODEL_FAILED",
            "SUMMARY,MODEL_TRUNCATED-provider-secret,MODEL_FAILED"
    })
    void knownFailureRetainsOnlyWhitelistedReasonAndActualUsageAtEveryStage(String phase, String supplied, String expected) {
        var planning = planning(10_000);
        ModelPermit permit = planning;
        ConsultationBatch batch = null;
        if (!"PLANNING".equals(phase)) {
            batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                    decision(planning, new Consult("Capacity?", "Safety?"))));
            if ("EXPERT".equals(phase)) permit = expertPermit(batch, batch.resource());
            else {
                expert(batch, batch.resource(), planning, answer("Capacity"));
                expert(batch, batch.safety(), planning, answer("Safe"));
                permit = summaryPermit(advance(batch));
            }
        }
        long consumed = scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        long reserved = scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        long modelCalls = scalar("SELECT consumed_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        long messages = count("ai_chat_message");
        var failure = new KnownFailure(supplied, new Usage(210, 30, true));
        if ("PLANNING".equals(phase)) {
            var result = assertInstanceOf(PlanningFailureResult.class, service.commitCoordinatorOutcome(
                    new CommitCoordinatorOutcome(permit.call(), permit.lease(), permit.callRevision(), permit.lease().workRevision(),
                            new StageSource(ModelPhase.PLANNING, permit.inputRef(), null, null), failure)));
            assertEquals(expected, result.reason());
            assertEquals(ExecutionOutcome.FAILED, result.root().outcome());
            assertEquals(1L, count("ai_team_work_item"));
        } else if ("EXPERT".equals(phase)) {
            assertEquals(ExecutionOutcome.FAILED, service.commitExpertResult(
                    expertCommand(batch, batch.resource(), planning, permit, failure)).outcome());
            assertEquals(expected, text("SELECT error_reason FROM ai_team_call WHERE id=?", batch.resource().consultationCallId()));
            assertEquals("FAILED", text("SELECT status FROM ai_team_call WHERE id=?", batch.resource().consultationCallId()));
            assertEquals(240L, scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?", batch.resource().child().workItemId()));
            assertEquals(0L, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", batch.resource().child().workItemId()));
            assertEquals("SETTLED", text("SELECT parent_settlement_state FROM ai_team_work_item WHERE id=?", batch.resource().child().workItemId()));
            var safety = expertPermitAfterOverageRejection(batch, planning);
            assertEquals("BUDGET_EXHAUSTED", safety.getMessage());
            // The rejected sibling releases its unused envelope in addition to the failed call's reservation.
            reserved -= ENVELOPE;
        } else {
            assertEquals(ExecutionOutcome.FAILED, service.commitSummaryResult(result(permit, failure)).outcome());
        }
        assertEquals(expected, text("SELECT error_reason FROM ai_team_call WHERE id=?", permit.call().callId()));
        assertEquals("FAILED", text("SELECT status FROM ai_team_call WHERE id=?", permit.call().callId()));
        assertEquals("REPORTED", text("SELECT usage_status FROM ai_team_call WHERE id=?", permit.call().callId()));
        assertEquals("SETTLED", text("SELECT settlement_state FROM ai_team_call WHERE id=?", permit.call().callId()));
        assertEquals(240L, scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?", permit.call().callId()));
        assertEquals(1L, scalar("SELECT count(*) FROM ai_team_call WHERE id=? AND settled_tokens>reserved_tokens", permit.call().callId()),
                "Overage warning must remain derivable when error_reason contains a model failure");
        assertEquals(consumed + 240, scalar("SELECT consumed_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(reserved - ENVELOPE, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(modelCalls + 1, scalar("SELECT consumed_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(messages, count("ai_chat_message"));
    }

    private TeamFailure expertPermitAfterOverageRejection(ConsultationBatch batch, ModelPermit planning) {
        var slot = batch.safety();
        var lease = service.claimExpert(new Claim(slot.child(), revision(slot.child()), "safety", Duration.ofMinutes(5)), 0,
                new StageSource(ModelPhase.EXPERT, slot.inputSnapshotId(), planning.call().callId(), batch.decisionDigest()));
        return assertThrows(TeamFailure.class, () -> admit(lease, ModelPhase.EXPERT));
    }

    @Test void lateOveragePreservesExistingFailureReason() {
        var permit=planning(10_000);
        service.commitCoordinatorOutcome(new CommitCoordinatorOutcome(permit.call(),permit.lease(),permit.callRevision(),permit.lease().workRevision(),
                new StageSource(ModelPhase.PLANNING,permit.inputRef(),null,null),new AnswerUnknownUsage("not a decision")));
        var command=new ReconcileConsultationUsage(permit.call(),scalar("SELECT revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT usage_revision FROM ai_team_call WHERE id=?",permit.call().callId()),
                scalar("SELECT settlement_revision FROM ai_team_call WHERE id=?",permit.call().callId()),new Usage(201,0,true));
        service.reconcileUsage(command);
        assertEquals("INVALID_COORDINATOR_DECISION",text("SELECT error_reason FROM ai_team_call WHERE id=?",permit.call().callId()));
        assertEquals(201L,scalar("SELECT settled_tokens FROM ai_team_call WHERE id=?",permit.call().callId()));
    }

    @Test void unknownExpertRetainsReservationAndSummaryHasMissingEvidenceWithoutInventedReply() throws Exception {
        var planning = planning(10_000);
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                decision(planning, new Consult("Capacity?", "Safety?"))));
        expert(batch, batch.resource(), planning, answer("Capacity verified"));
        expert(batch, batch.safety(), planning, new Uncertain("connection lost after send"));
        assertEquals("UNKNOWN", text("SELECT status FROM ai_team_call WHERE id=?", batch.safety().consultationCallId()));
        assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE consultation_call_id=? AND kind='CONSULTATION_REPLY'", batch.safety().consultationCallId()));
        assertEquals(ENVELOPE, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", batch.safety().child().workItemId()));
        var summary = advance(batch);
        assertEquals(MissingReason.REMOTE_UNKNOWN, summary.evidence().get(1).missingReason());
        assertNull(summary.evidence().get(1).replyMessageId());
        var stored = tx.execute(status -> runtime.verified(ROOT, ModelPhase.SUMMARY));
        assertNotNull(stored);
        assertNull(stored.slot2().replyMessageId());
        assertNull(stored.slot2().expertCallId());
        assertEquals(MissingReason.REMOTE_UNKNOWN, stored.slot2().missingReason());
        var document = runtime.document(stored);
        var context = json.readValue(document.turns().get(0).text(), ConsultationRuntimeInputs.SummaryContext.class);
        assertNull(context.security().reply());
        assertEquals(MissingReason.REMOTE_UNKNOWN, context.security().missingReason());
        assertEquals("Capacity verified", context.operations().reply().answer());
        var permit = summaryPermit(summary);
        assertEquals(ExecutionOutcome.PARTIAL, service.commitSummaryResult(result(permit, answer("Safety reply unavailable; capacity verified"))).outcome());
        assertEquals(1L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(ENVELOPE, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertTranscript(batch, permit, 1);
    }

    @Test void cancellationUsesActualUserActorAndRejectsOldExpertResultAndTranscriptReply() {
        var planning = planning(10_000);
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                decision(planning, new Consult("Capacity?", "Safety?"))));
        var permit = expertPermit(batch, batch.resource());
        var oldResult = expertCommand(batch, batch.resource(), planning, permit, answer("Late answer"));
        long eventSeq = scalar("SELECT last_event_seq FROM ai_chat_session WHERE id=?", ROOT.sessionId());
        var cancelled = service.cancelTree(new CancelTree(ROOT, revision(ROOT), 0,
                new UserCancellation(new Initiator("1", "127.0.0.1"))));
        assertEquals(ExecutionState.FINISHED, cancelled.state());
        assertEquals(1L, scalar("SELECT cancellation_generation FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(3L, scalar("SELECT count(*) FROM ai_team_work_item WHERE state='FINISHED'"));
        assertTrue(scalar("SELECT count(*) FROM ai_team_event WHERE seq>? AND actor_kind='USER' AND actor_user_id=1", eventSeq) > 0);
        assertEquals(0L, scalar("SELECT count(*) FROM ai_team_event WHERE seq>? AND (actor_kind<>'USER' OR actor_user_id<>1 OR actor_user_id IS NULL)", eventSeq));
        var beforeLateReply = footprint();
        assertThrows(TeamFailure.class, () -> service.commitExpertResult(oldResult));
        assertThrows(TeamFailure.class, () -> tx.execute(status -> consultationTranscript.appendReply(
                new TeamConsultationPorts.ConsultationReply(permit.call(), batch.resource().consultationCallId(),
                        batch.resource().requestMessageId(), "Late answer", permit.callRevision(), admission(planning), permit.lease()))));
        assertEquals(beforeLateReply, footprint());
        assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REPLY'"));
        assertEquals(0L, scalar("SELECT count(*) FROM ai_team_model_input WHERE model_phase='SUMMARY'"));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void exactPrecommittedBudgetMustRemainAvailableToExpertAndSummaryCapture(boolean unknownExpert) {
        // C0 reports 120 used; three 200-token envelopes exactly fill the remaining 600.
        // This must succeed without an extra, unreserved 200-token cushion for input capture.
        var planning = planning(USAGE.inputTokens() + USAGE.outputTokens() + 3 * ENVELOPE);
        var batch = assertInstanceOf(ConsultationBatch.class, service.commitCoordinatorDecision(
                decision(planning, new Consult("Capacity?", "Safety?"))));
        assertEquals(0L, scalar("SELECT max_tokens-consumed_tokens-reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        expert(batch, batch.resource(), planning, answer("Capacity verified"));
        expert(batch, batch.safety(), planning, unknownExpert ? new Uncertain("REMOTE_OUTCOME_UNKNOWN") : answer("Safety verified"));
        assertTrue(scalar("SELECT max_tokens-consumed_tokens-reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()) < ENVELOPE,
                "Summary must use its own reservation even when free root budget cannot fund a second envelope");
        var permit = summaryPermit(advance(batch));
        assertEquals(unknownExpert ? ExecutionOutcome.PARTIAL : ExecutionOutcome.COMPLETED,
                service.commitSummaryResult(result(permit, answer("Final answer"))).outcome());
        assertEquals(6L, scalar("SELECT calls_admitted_total FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(4L, scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='MODEL'"));
        assertEquals(2L, scalar("SELECT count(*) FROM ai_team_call WHERE call_kind='CONSULTATION'"));
        assertEquals(unknownExpert ? ENVELOPE : 0L, scalar("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        assertEquals(unknownExpert ? 1L : 0L, scalar("SELECT reserved_model_calls FROM ai_team_work_item WHERE id=?", ROOT.workItemId()));
        if (unknownExpert) {
            assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE consultation_call_id=? AND kind='CONSULTATION_REPLY'", batch.safety().consultationCallId()));
        }
    }

    private ModelPermit planning(long budget) {
        tx.execute(status -> {
            var session = em.find(AiChatSession.class, ROOT.sessionId(), LockModeType.PESSIMISTIC_WRITE);
            em.find(AiTeamTopic.class, ROOT.topicId(), LockModeType.PESSIMISTIC_WRITE);
            var message = new AiChatMessage();
            message.setSessionId(ROOT.sessionId()); message.setTopicId(ROOT.topicId()); message.setRole("user");
            message.setContent("Synthetic root user question"); message.setKind(MessageKind.TEXT);
            message.setSenderKind(ActorKind.USER); message.setSenderUserId(1L); message.setInitiatorUserId(1L);
            message.setSenderDisplayNameSnapshot("consult-user"); message.setProvenanceType(ProvenanceType.USER_SUBMISSION);
            message.setReceptionOperationId("consult-reception"); message.setPayloadSchemaVersion(1); message.setPayloadJson("{}");
            message.setCreatedAt(now()); message.setUpdatedAt(now());
            session.setLastMessageSeq(Math.incrementExact(session.getLastMessageSeq()));
            session.setMessageCount(Math.incrementExact(session.getMessageCount())); message.setMessageSeq(session.getLastMessageSeq());
            em.persist(message); em.flush(); sourceMessageId = message.getId();
            var root = new AiTeamWorkItem(); root.setId(ROOT.workItemId()); root.setSessionId(ROOT.sessionId()); root.setTopicId(ROOT.topicId());
            root.setBudgetMode(budgetMode);
            root.setRootWorkItemId(root.getId()); root.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS);
            root.setCollaborationStage(CollaborationStage.PLANNING); root.setState(ExecutionState.QUEUED);
            root.setRecipientParticipantId(COORDINATOR); root.setCoordinatorParticipantId(COORDINATOR);
            root.setExecutionOwnerId(COORDINATOR); root.setInitiatorUserId(1L);
            root.setScopeSnapshotId(UUID.randomUUID().toString()); root.setScopeSchemaVersion(1); root.setScopeCapturedAt(now());
            String scope = encode(Map.of("schemaVersion", 1, "capability", "MODEL_ONLY_NO_RESOURCES", "sessionId", ROOT.sessionId(),
                    "initiator", new Initiator("1", "127.0.0.1"), "hosts", List.of(), "toolsAllowed", false, "resourceDiscoveryAllowed", false));
            root.setScopeSnapshotJson(scope); root.setScopeDigest(digest(scope));
            root.setMaxModelCalls(4L); root.setMaxCalls(6L); root.setMaxDepth(1); root.setMaxRounds(1); root.setMaxChildren(2L);
            root.setMaxTokens(budget); root.setDeadlineAt(now().plusMinutes(10));
            root.setBudgetJson(encode(Map.of("maxModelCalls", 4, "maxCalls", 6, "maxTokens", budget, "maxDepth", 1, "maxRounds", 1, "maxChildren", 2)));
            root.setCreatedAt(now()); root.setUpdatedAt(now()); em.persist(root); em.flush();
            runtime.capturePlanning(ROOT, sourceMessageId); em.flush();
            var reception = em.find(AiTeamReceptionOperation.class, "consult-reception");
            reception.setStatus(ReceptionStatus.APPLIED); reception.setResultSchemaVersion(1);
            reception.setResultJson(encode(Map.of("messageId", message.getId().toString(), "workItemIds", List.of(root.getId()))));
            return null;
        });
        var lease = service.claim(new Claim(ROOT, revision(ROOT), "planning-worker", Duration.ofMinutes(5))).orElseThrow();
        String utcNowSql = "CAST(FORMATDATETIME(CURRENT_TIMESTAMP,'yyyy-MM-dd HH:mm:ss.SSSSSS','en','UTC') AS TIMESTAMP(6))";
        var timeFacts = jdbc.queryForMap("SELECT CAST(lease_expires_at AS VARCHAR) AS lease_wall, "
                + "CAST(CURRENT_TIMESTAMP AS VARCHAR) AS db_now, CAST(" + utcNowSql + " AS VARCHAR) AS db_utc_now "
                + "FROM ai_team_work_item WHERE id=?", ROOT.workItemId());
        var persistedLease = jdbc.queryForObject("SELECT lease_expires_at FROM ai_team_work_item WHERE id=?",
                (row, index) -> row.getObject(1, LocalDateTime.class), ROOT.workItemId());
        assertNotNull(persistedLease);
        var expectedLease = LocalDateTime.ofInstant(lease.expiresAt(), ZoneOffset.UTC);
        assertTrue(Duration.between(expectedLease, persistedLease).abs().compareTo(Duration.ofNanos(1_000)) <= 0,
                () -> "UTC lease must round-trip through TIMESTAMP(6) within one microsecond; expected=" + expectedLease + "; " + timeFacts);
        assertEquals(1L, scalar("SELECT count(*) FROM ai_team_work_item WHERE id=? AND lease_expires_at>" + utcNowSql, ROOT.workItemId()),
                () -> "Installed UTC admission expression must observe an unexpired lease; " + timeFacts);
        return admit(lease, ModelPhase.PLANNING);
    }

    private ModelPermit admit(Lease lease, ModelPhase phase) {
        var snapshot = tx.execute(status -> runtime.verified(lease.run().work(), phase).snapshot());
        assertNotNull(snapshot);
        return service.admitCall(new AdmitCall(lease, snapshot.configDigest(), snapshot.id(), snapshot.inputDigest(),
                budgetMode==TeamBudgetMode.ACTUAL_USAGE?0:ENVELOPE, OUTPUT_TOKENS,budgetMode));
    }

    private CommitCoordinatorDecision decision(ModelPermit permit, Decision decision) {
        return new CommitCoordinatorDecision(permit.call(), permit.lease(), permit.callRevision(), permit.lease().workRevision(),
                new StageSource(ModelPhase.PLANNING, permit.inputRef(), null, null),
                new ParsedDecision(decision, new TeamCoordinatorDecisionParser().digest(decision)), new ReportedUsage(USAGE));
    }

    private ModelPermit expertPermit(ConsultationBatch batch, SlotRefs slot) {
        var source = new StageSource(ModelPhase.EXPERT, slot.inputSnapshotId(), planningCallId(), batch.decisionDigest());
        var lease = service.claimExpert(new Claim(slot.child(), revision(slot.child()), "expert-" + slot.slot(), Duration.ofMinutes(5)), 0, source);
        assertEquals(slot.runId(), lease.run().runId(), "Child claim must reuse its prebuilt run");
        return admit(lease, ModelPhase.EXPERT);
    }

    private CommitExpertResult expert(ConsultationBatch batch, SlotRefs slot, ModelPermit planning, ModelResult outcome) {
        var permit = expertPermit(batch, slot);
        var command = expertCommand(batch, slot, planning, permit, outcome);
        var finished = service.commitExpertResult(command);
        assertEquals(ExecutionState.FINISHED, finished.state());
        assertEquals(outcome instanceof Uncertain ? ExecutionOutcome.UNKNOWN : ExecutionOutcome.COMPLETED, finished.outcome());
        return command;
    }

    private CommitExpertResult expertCommand(ConsultationBatch batch, SlotRefs slot, ModelPermit planning, ModelPermit permit, ModelResult outcome) {
        return new CommitExpertResult(ROOT, 0, slot.slot(), slot.consultationCallId(),
                new StageSource(ModelPhase.EXPERT, slot.inputSnapshotId(), planning.call().callId(), batch.decisionDigest()),
                result(permit, outcome), admission(planning));
    }

    private TeamConsultationPorts.RootAdmissionRef admission(ModelPermit planning) {
        return new TeamConsultationPorts.RootAdmissionRef(planning.call().run(), planning.lease().fence(), 0);
    }

    private AdvanceResult advance(ConsultationBatch batch) {
        return service.advanceRoot(new AdvanceRoot(ROOT, revision(ROOT), 0, batch.decisionDigest()));
    }

    private ModelPermit summaryPermit(AdvanceResult summary) {
        assertEquals(AdvanceStatus.SUMMARY_QUEUED, summary.status());
        var lease = service.claim(new Claim(ROOT, summary.root().revision(), "summary-worker", Duration.ofMinutes(5))).orElseThrow();
        var permit = admit(lease, ModelPhase.SUMMARY);
        assertEquals(summary.summarySource().inputSnapshotId(), permit.inputRef());
        return permit;
    }

    private CommitResult result(ModelPermit permit, ModelResult outcome) { return new CommitResult(permit.call(), permit.lease(), permit.callRevision(), outcome); }
    private Answer answer(String value) { return new Answer(value, USAGE); }
    private String planningCallId() { return text("SELECT id FROM ai_team_call WHERE model_phase='PLANNING'"); }
    private long revision(WorkRef work) { return scalar("SELECT revision FROM ai_team_work_item WHERE id=?", work.workItemId()); }

    private void assertBatch(ConsultationBatch batch, ModelPermit planning) {
        assertEquals(ExecutionState.WAITING_CHILDREN, batch.root().state());
        assertNull(batch.root().activeRunId());
        assertEquals(3L, count("ai_team_work_item")); assertEquals(3L, count("ai_team_run"));
        assertEquals(3L, count("ai_team_call")); assertEquals(3L, count("ai_team_model_input"));
        assertEquals(2, guardedInputs.experts);
        for (var slot : List.of(batch.resource(), batch.safety())) {
            assertEquals("QUEUED", text("SELECT state FROM ai_team_run WHERE id=?", slot.runId()));
            assertEquals(planning.call().callId(), text("SELECT parent_call_id FROM ai_team_call WHERE id=?", slot.consultationCallId()));
            assertEquals(slot.consultationCallId(), text("SELECT consultation_call_id FROM ai_team_model_input WHERE id=?", slot.inputSnapshotId()));
            assertEquals(planning.inputRef(), text("SELECT base_input_id FROM ai_team_model_input WHERE id=?", slot.inputSnapshotId()));
            assertEquals(0L, scalar("SELECT reserved_model_calls FROM ai_team_call WHERE id=?", slot.consultationCallId()));
        }
    }

    private void assertTranscript(ConsultationBatch batch, ModelPermit finalPermit, int replies) {
        assertEquals(2L, scalar("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REQUEST'"));
        assertEquals((long) replies, scalar("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REPLY'"));
        assertEquals(1L, scalar("SELECT count(*) FROM ai_chat_message WHERE kind='RESULT'"));
        assertEquals(2L, count("ai_team_message_mention"));
        for (var slot : List.of(batch.resource(), batch.safety())) {
            var requestId = Long.valueOf(slot.requestMessageId());
            String participant = slot.slot() == ExpertSlot.RESOURCE ? RESOURCE : SAFETY;
            String identity = slot.slot() == ExpertSlot.RESOURCE ? ProfessionalRegistration.operations().identityId() : ProfessionalRegistration.security().identityId();
            assertEquals(COORDINATOR, text("SELECT sender_participant_id FROM ai_chat_message WHERE id=?", requestId));
            assertEquals(ProfessionalRegistration.IDENTITY_ID, text("SELECT sender_agent_identity_id FROM ai_chat_message WHERE id=?", requestId));
            assertEquals(slot.consultationCallId(), text("SELECT call_id FROM ai_chat_message WHERE id=?", requestId));
            assertEquals(participant, text("SELECT participant_id FROM ai_team_message_mention WHERE message_id=? AND purpose='CONSULT'", requestId));
            assertEquals(0L, scalar("SELECT count(*) FROM ai_team_message_mention WHERE message_id=? AND ordinal<>0", requestId));
            assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE consultation_call_id=? AND kind='CONSULTATION_REPLY' AND (sender_participant_id<>? OR sender_agent_identity_id<>? OR reply_to_message_id<>? OR reply_to_message_id IS NULL)",
                    slot.consultationCallId(), participant, identity, requestId));
        }
        assertEquals(COORDINATOR, text("SELECT sender_participant_id FROM ai_chat_message WHERE call_id=?", finalPermit.call().callId()));
        assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE sender_kind='AGENT' AND (provenance_type<>'AGENT_RUN' OR initiator_user_id<>1)"));
        assertEquals(0L, scalar("SELECT count(*) FROM ai_chat_message WHERE kind='CONSULTATION_REPLY' AND call_id=consultation_call_id"));
        assertEquals(1L, scalar("SELECT sender_user_id FROM ai_chat_message WHERE id=?", sourceMessageId));
        assertEquals(1L, scalar("SELECT initiator_user_id FROM ai_chat_message WHERE id=?", sourceMessageId));
        assertTrue(scalar("SELECT count(*) FROM ai_team_event WHERE type='call.changed'") >= 6);
    }

    /** Observe the exact source guard before delegating to the real runtime writer and schema guards. */
    private final class GuardedInputs implements TeamConsultationPorts.Inputs {
        int experts, summaries;
        public String createExpertInput(TeamConsultationPorts.ExpertInput c) {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(ExecutionState.RUNNING, em.find(AiTeamWorkItem.class, c.root().workItemId()).getState());
            var id = runtime.createExpertInput(c); em.flush(); experts++; return id;
        }
        public String createSummaryInput(TeamConsultationPorts.SummaryInput c) {
            var root = em.find(AiTeamWorkItem.class, c.root().workItemId());
            assertEquals(ExecutionState.WAITING_CHILDREN, root.getState());
            assertEquals(CollaborationStage.CONSULTING, root.getCollaborationStage());
            assertNull(root.getActiveRunId()); assertNull(root.getLeaseOwnerId()); assertNull(root.getLeaseExpiresAt());
            assertEquals(root.getRevision().longValue(), c.advanceGuard().expectedRootRevision());
            assertEquals(root.getCancellationGeneration().longValue(), c.advanceGuard().expectedCancellationGeneration());
            var planning = inputStore.find(c.root(), ModelPhase.PLANNING).orElseThrow();
            String frozenI0 = planning.snapshot().inputJson();
            String frozenI0Digest = planning.snapshot().inputDigest();
            long originalCutoff = planning.snapshot().messageCutoffSeq();
            long sourceSeq = em.find(AiChatMessage.class, planning.snapshot().sourceMessageId()).getMessageSeq();
            long persistedHighWater = em.find(AiChatSession.class, c.root().sessionId()).getLastMessageSeq();
            var evidenceMessages = new ArrayList<AiChatMessage>();
            for (var evidence : List.of(c.resource(), c.safety())) {
                var requests = em.createQuery("select m from AiChatMessage m where m.sessionId=:s and m.consultationCallId=:q and m.kind=:k", AiChatMessage.class)
                        .setParameter("s", c.root().sessionId()).setParameter("q", evidence.consultationCallId())
                        .setParameter("k", MessageKind.CONSULTATION_REQUEST).getResultList();
                assertEquals(1, requests.size());
                evidenceMessages.add(requests.get(0));
                if (evidence.replyMessageId() != null) {
                    var reply = em.find(AiChatMessage.class, Long.valueOf(evidence.replyMessageId()));
                    assertNotNull(reply);
                    assertEquals(evidence.consultationCallId(), reply.getConsultationCallId());
                    assertEquals(requests.get(0).getId(), reply.getReplyToMessageId());
                    evidenceMessages.add(reply);
                }
            }
            var id = runtime.createSummaryInput(c); em.flush();
            var captured = inputStore.find(c.root(), ModelPhase.SUMMARY).orElseThrow();
            assertEquals(id, captured.snapshot().id());
            assertEquals(planning.snapshot().sourceMessageId(), captured.snapshot().sourceMessageId());
            assertTrue(sourceSeq < captured.snapshot().messageCutoffSeq(), "Summary evidence cutoff must extend beyond the original USER source");
            assertTrue(captured.snapshot().messageCutoffSeq() <= persistedHighWater, "Summary cutoff must be a persisted message high-water mark");
            for (var message : evidenceMessages) {
                assertTrue(message.getMessageSeq() <= captured.snapshot().messageCutoffSeq(),
                        "Summary cutoff must include every bound request and actual reply");
            }
            var unchangedPlanning = inputStore.find(c.root(), ModelPhase.PLANNING).orElseThrow();
            assertEquals(originalCutoff, unchangedPlanning.snapshot().messageCutoffSeq());
            assertEquals(frozenI0, unchangedPlanning.snapshot().inputJson());
            assertEquals(frozenI0Digest, unchangedPlanning.snapshot().inputDigest());
            summaries++; return id;
        }
    }

    private final class FixturePolicy implements TeamConsultationPorts.Policy {
        public void requireEligible(WorkRef root, long user) {
            assertEquals(ROOT, root); assertEquals(1L, user);
            assertEquals(org.hibernate.ConnectionReleaseMode.ON_CLOSE,
                    em.unwrap(org.hibernate.engine.spi.SessionImplementor.class).getJdbcCoordinator()
                            .getLogicalConnection().getConnectionHandlingMode().getReleaseMode());
            em.unwrap(org.hibernate.Session.class).doWork(connection ->
                    assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation()));
        }
        public Speaker expert(WorkRef root, ExpertSlot slot) {
            assertEquals(ROOT, root);
            return slot == ExpertSlot.RESOURCE ? new Speaker(RESOURCE, ProfessionalRegistration.operations().identityId())
                    : new Speaker(SAFETY, ProfessionalRegistration.security().identityId());
        }
        public TeamConsultationPorts.Envelopes envelopes(WorkRef root) {
            assertEquals(ROOT, root);
            if(policyRejectsBudget) throw new TeamFailure(409,"BUDGET_EXHAUSTED");
            long tokens=(budgetMode==TeamBudgetMode.ACTUAL_USAGE)^invalidEnvelope?0:ENVELOPE;
            return new TeamConsultationPorts.Envelopes(tokens,tokens,tokens);
        }
    }

    /** Fake deployment metadata and a deterministic protocol counter; no provider or credentials. */
    private static final class LocalCatalog implements RuntimeTrustedCatalog {
        private final FixedModelConfiguration config;
        private final TokenCounter counter = new TokenCounter() {
            public String id() { return "consult-fixture-counter-v1"; }
            public long upperBound(FixedModelConfiguration c, String system, List<TeamModelAdapter.Turn> turns) {
                assertFalse(system.isBlank()); assertFalse(turns.isEmpty()); return INPUT_TOKENS;
            }
        };
        LocalCatalog() {
            var draft = new FixedModelConfiguration("openai", "fixture-model", "https://provider.invalid", "/v1/chat/completions", 0.2, 0.9,
                    Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(20), 1, (int) OUTPUT_TOKENS,
                    new CredentialReference("synthetic-fixture", "v1"), "0".repeat(64));
            config = new FixedModelConfiguration(draft.provider(), draft.model(), draft.baseUrl(), draft.chatCompletionsPath(),
                    draft.temperature(), draft.topP(), draft.connectTimeout(), draft.readTimeout(), draft.overallTimeout(), 1,
                    (int) OUTPUT_TOKENS, draft.credential(), FixedModelConfigurationDigest.compute(draft));
        }
        public ProfessionalRegistration requireModelReadyRegistration() { return ProfessionalRegistration.coordinator(); }
        public Optional<Template> template(String ref) {
            return known(ref) ? Optional.of(new Template(ref, "v1", "Synthetic MODEL_ONLY professional; return data only.")) : Optional.empty();
        }
        public Optional<FixedModelConfiguration> configuration(String ref) { return known(ref) ? Optional.of(config) : Optional.empty(); }
        public Optional<TokenCounter> counter(FixedModelConfiguration c) { return config.equals(c) ? Optional.of(counter) : Optional.empty(); }
        public Optional<TokenCounter> counter(FixedModelConfiguration c, String id) { return counter.id().equals(id) ? counter(c) : Optional.empty(); }
        public boolean credentialAvailable(CredentialReference ref) { return config.credential().equals(ref); }
        private boolean known(String ref) {
            return List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security())
                    .stream().anyMatch(r -> r.templateRef().equals(ref));
        }
    }

    private List<Object> footprint() {
        return List.of(count("ai_team_work_item"), count("ai_team_run"), count("ai_team_call"), count("ai_team_model_input"),
                count("ai_chat_message"), count("ai_team_message_mention"), count("ai_team_event"),
                jdbc.queryForList("SELECT id,revision,budget_revision,calls_admitted_total,reserved_model_calls,reserved_tokens,consumed_model_calls,consumed_tokens FROM ai_team_work_item ORDER BY id"));
    }
    private long count(String table) { return scalar("SELECT count(*) FROM " + table); }
    private long scalar(String sql, Object... arguments) { return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, arguments)); }
    private String text(String sql, Object... arguments) { return jdbc.queryForObject(sql, String.class, arguments); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (Exception failure) { throw new AssertionError(failure); }
    }
    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception failure) { throw new AssertionError(failure); }
    }
    private static final class TickingClock extends Clock {
        private final Instant origin = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        private final AtomicLong ticks = new AtomicLong();
        void advance(Duration duration) { ticks.addAndGet(duration.toMillis()); }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        public Instant instant() { return origin.plusMillis(ticks.getAndIncrement()); }
    }
}
