package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.repository.*;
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
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static com.easyshell.server.ai.team.execution.TeamConsultationContract.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real latest Flyway + JPA + state admission. No provider, no mocked MODEL cancellation column. */
class PhaseAwareRuntimeFlywayJpaTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Clock clock = Clock.systemUTC();
    private final WorkRef root = new WorkRef("phase-session", "phase-topic", UUID.nameUUIDFromBytes(
            "team-root:phase-session:phase-reception".getBytes(StandardCharsets.UTF_8)).toString());
    private SessionFactory factory;
    private EntityManager em;
    private TransactionTemplate tx;
    private JdbcTemplate jdbc;
    private DefaultTeamConsultationService execution;
    private PhaseAwareRuntimeInputs resolver;
    private RuntimeWorkerQualification qualification;
    private long userId;

    @BeforeEach void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:phase_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(ds).load().migrate(); jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','phase-user','fixture-only')"); userId = 1;
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,runtime_mode) VALUES(?,1,'phase',0,'CONSULTATION_V1')", root.sessionId());
        var registrations = List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security());
        for (int n = 0; n < registrations.size(); n++) {
            var r = registrations.get(n); String seat = "seat-" + n;
            jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES(?,'PROFESSIONAL',?,?,'ACTIVE',?,CURRENT_TIMESTAMP)",
                    r.identityId(), r.registrationKey(), r.templateRef(), seat);
            jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES(?,?,'AGENT',?,'PROFESSIONAL',?,?,'ACTIVE',?,CURRENT_TIMESTAMP)",
                    seat, root.sessionId(), r.identityId(), r.templateRef(), n == 0 ? "COORDINATOR" : "EXPERT", seat);
        }
        jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES(?,?,'topic','seat-0','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", root.topicId(), root.sessionId());
        jdbc.update("UPDATE ai_chat_session SET coordinator_participant_id='seat-0',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP WHERE id=?", root.sessionId());
        jdbc.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('phase-reception',?,1,'SEND_MESSAGE','fixture-key',1,'fixture-request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00')", root.sessionId());
        var cfg = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class, AiTeamParticipant.class,
                AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class, AiTeamMessageMention.class,
                AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class, AiTeamModelInput.class)) cfg.addAnnotatedClass(type);
        cfg.getProperties().put("hibernate.connection.datasource", ds); cfg.setProperty("hibernate.hbm2ddl.auto", "none");
        cfg.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD"); factory = cfg.buildSessionFactory();
        var manager = new JpaTransactionManager(factory); manager.setJpaDialect(new HibernateJpaDialect()); tx = new TransactionTemplate(manager);
        em = SharedEntityManagerCreator.createSharedEntityManager(factory); var repos = new JpaRepositoryFactory(em);
        var users = new LiteUserAccess(repos.getRepository(UserRepository.class)); var filter = new SensitiveDataFilter();
        var config = configuration();
        var counter = new RuntimeTrustedCatalog.TokenCounter() {
            public String id() { return "phase-fixture-v1"; }
            public long upperBound(FixedModelConfiguration c, String system, List<TeamModelAdapter.Turn> turns) { return 100; }
        };
        var catalog = new FixedRuntimeTrustedCatalog(registrations.stream().map(r -> new FixedRuntimeTrustedCatalog.Entry(
                new RuntimeTrustedCatalog.Template(r.templateRef(), "v1", "Synthetic tool-free role"), config)).toList(),
                List.of(new FixedRuntimeTrustedCatalog.VerifiedCounter(config::equals, counter)), counter.id(), config.credential()::equals);
        var model = new TeamRuntimePolicy(new TeamRuntimePolicy.Options(true, true, 720, 1000, 100, Duration.ofMinutes(5)), em, users, catalog, clock);
        var consult = new ConsultationRuntimePolicy(model, true); var store = new JpaConsultationInputStore(em);
        var inputs = new ConsultationRuntimeInputs(consult, catalog, new JpaConsultationCaptureAuthority(em, store, consult, users,
                new TeamCoordinatorDecisionParser(), clock), store, filter, json, clock, model.options(), manager);
        var central = new RuntimeConsultationExecutionPolicy(em, model, consult, new RuntimeTeamRosterProvider(model, consult, catalog),
                new TeamConsultationPorts.Envelopes(200, 200, 200));
        qualification = new RuntimeWorkerQualification(model, central);
        var appender = new DefaultTeamTranscriptAppender(em, users, filter, json, new TeamFeaturePolicy(true));
        execution = new DefaultTeamConsultationService(em, repos.getRepository(AiChatSessionRepository.class),
                repos.getRepository(AiTeamWorkItemRepository.class), repos.getRepository(AiTeamRunRepository.class),
                repos.getRepository(AiTeamCallRepository.class), repos.getRepository(AiTeamModelInputRepository.class), central, inputs,
                new TeamConsultationTranscript(em, appender), appender, new TeamExecutionLifecycleEvents(appender), users, json, clock, manager);
        resolver = new PhaseAwareRuntimeInputs(em, new TeamRuntimeInputs(em, new JpaRuntimeInputStore(em), model, catalog, filter, json, clock, manager),
                inputs, store, consult, users, json, clock, manager);
        tx.executeWithoutResult(status -> {
            var session = em.find(AiChatSession.class, root.sessionId());
            var m = new AiChatMessage(); m.setSessionId(root.sessionId()); m.setTopicId(root.topicId()); m.setRole("user");
            m.setKind(MessageKind.TEXT); m.setContent("Synthetic root question"); m.setSenderKind(ActorKind.USER);
            m.setSenderUserId(1L); m.setInitiatorUserId(1L); m.setSenderDisplayNameSnapshot("phase-user");
            m.setProvenanceType(ProvenanceType.USER_SUBMISSION); m.setReceptionOperationId("phase-reception");
            m.setPayloadSchemaVersion(1); m.setPayloadJson("{}"); m.setCreatedAt(now()); m.setUpdatedAt(now()); m.setMessageSeq(1L);
            session.setLastMessageSeq(1L); session.setMessageCount(1); em.persist(m); em.flush();
            var w = new AiTeamWorkItem(); w.setId(root.workItemId()); w.setSessionId(root.sessionId()); w.setTopicId(root.topicId());
            w.setRootWorkItemId(w.getId()); w.setExecutionPlan(ExecutionPlan.ONE_ROUND_TWO_EXPERTS); w.setCollaborationStage(CollaborationStage.PLANNING);
            w.setState(ExecutionState.QUEUED); w.setRecipientParticipantId("seat-0"); w.setCoordinatorParticipantId("seat-0");
            w.setExecutionOwnerId("seat-0"); w.setInitiatorUserId(1L); w.setScopeSnapshotId(UUID.randomUUID().toString());
            w.setScopeSchemaVersion(1); w.setScopeCapturedAt(now());
            String scope = encode(Map.of("schemaVersion", 1, "capability", "MODEL_ONLY_NO_RESOURCES", "sessionId", root.sessionId(),
                    "initiator", new Initiator("1", "fixture"), "hosts", List.of(), "toolsAllowed", false, "resourceDiscoveryAllowed", false));
            w.setScopeSnapshotJson(scope); w.setScopeDigest(sha(scope)); w.setMaxModelCalls(4L); w.setMaxCalls(6L);
            w.setMaxDepth(1); w.setMaxRounds(1); w.setMaxChildren(2L); w.setMaxTokens(720L); w.setDeadlineAt(now().plusMinutes(5));
            w.setBudgetJson(encode(Map.of("maxModelCalls", 4, "maxCalls", 6, "maxTokens", 720, "maxDepth", 1, "maxRounds", 1, "maxChildren", 2)));
            w.setCreatedAt(now()); w.setUpdatedAt(now()); em.persist(w); em.flush(); inputs.capturePlanning(root, m.getId());
            var reception = em.find(AiTeamReceptionOperation.class, "phase-reception"); reception.setStatus(ReceptionStatus.APPLIED);
            reception.setResultSchemaVersion(1); reception.setResultJson(encode(Map.of("messageId", m.getId().toString(), "workItemIds", List.of(w.getId()))));
        });
    }
    @AfterEach void close() { if (factory != null) factory.close(); }

    @Test void allThreePhasesResolveWithNullModelColumnAndExactlyReservedEnvelopes() {
        var planningLease = execution.claim(new Claim(root, revision(root), "planner", Duration.ofMinutes(1))).orElseThrow();
        var planning = admitResolve(planningLease);
        var decision = new Consult("Resource question", "Safety question");
        var batch = assertInstanceOf(ConsultationBatch.class, execution.commitCoordinatorDecision(new CommitCoordinatorDecision(
                planning.call(), planning.lease(), planning.callRevision(), planning.lease().workRevision(),
                new StageSource(ModelPhase.PLANNING, planning.inputRef(), null, null),
                new ParsedDecision(decision, new TeamCoordinatorDecisionParser().digest(decision)), new ReportedUsage(new Usage(100, 20, true)))));
        assertEquals(0L, scalar("select max_tokens-consumed_tokens-reserved_tokens from ai_team_work_item where id=?", root.workItemId()));
        for (var slot : List.of(batch.resource(), batch.safety())) {
            tx.executeWithoutResult(status -> {
                var child = em.find(AiTeamWorkItem.class, slot.child().workItemId());
                assertTrue(qualification.consultationEligible(em.find(AiChatSession.class, root.sessionId()),
                        em.find(AiTeamTopic.class, root.topicId()), child, userId));
            });
            var lease = execution.claimExpert(new Claim(slot.child(), revision(slot.child()), "expert", Duration.ofMinutes(1)), 0,
                    new StageSource(ModelPhase.EXPERT, slot.inputSnapshotId(), planning.call().callId(), batch.decisionDigest()));
            var permit = admitResolve(lease);
            execution.commitExpertResult(new CommitExpertResult(root, 0, slot.slot(), slot.consultationCallId(),
                    new StageSource(ModelPhase.EXPERT, slot.inputSnapshotId(), planning.call().callId(), batch.decisionDigest()),
                    new CommitResult(permit.call(), permit.lease(), permit.callRevision(), new AnswerUnknownUsage("Real expert answer")),
                    new TeamConsultationPorts.RootAdmissionRef(planning.call().run(), planning.lease().fence(), 0)));
        }
        tx.executeWithoutResult(status -> {
            var session = em.find(AiChatSession.class, root.sessionId(), LockModeType.PESSIMISTIC_WRITE);
            var reception = new AiTeamReceptionOperation(); reception.setId("late-user-reception"); reception.setSessionId(root.sessionId());
            reception.setRequesterUserId(1L); reception.setOperationType(OperationType.SEND_MESSAGE); reception.setStatus(ReceptionStatus.ACCEPTED);
            reception.setIdempotencyKeyDigest("late-user-key"); reception.setLookupDigestVersion(1); reception.setRequestDigest("late-request");
            reception.setRequestDigestVersion(1); reception.setCreatedAt(now()); reception.setUpdatedAt(now());
            reception.setApplyDeadlineAt(now().plusMinutes(1)); reception.setIdempotencyExpiresAt(now().plusDays(1)); em.persist(reception);
            var m = new AiChatMessage(); m.setSessionId(root.sessionId()); m.setTopicId(root.topicId()); m.setRole("user");
            m.setKind(MessageKind.TEXT); m.setSenderKind(ActorKind.USER); m.setSenderUserId(1L); m.setInitiatorUserId(1L);
            m.setSenderDisplayNameSnapshot("phase-user"); m.setProvenanceType(ProvenanceType.USER_SUBMISSION);
            m.setReceptionOperationId(reception.getId()); m.setContent("LATE_USER_NOT_IN_I0"); m.setPayloadSchemaVersion(1); m.setPayloadJson("{}");
            m.setCreatedAt(now()); m.setUpdatedAt(now()); session.setLastMessageSeq(session.getLastMessageSeq() + 1);
            session.setMessageCount(session.getMessageCount() + 1); m.setMessageSeq(session.getLastMessageSeq()); em.persist(m); em.flush();
            reception.setStatus(ReceptionStatus.APPLIED); reception.setResultSchemaVersion(1);
            reception.setResultJson(encode(Map.of("messageId", m.getId().toString(), "workItemIds", List.of())));
        });
        var summary = execution.advanceRoot(new AdvanceRoot(root, revision(root), 0, batch.decisionDigest()));
        assertEquals(AdvanceStatus.SUMMARY_QUEUED, summary.status());
        var lease = execution.claim(new Claim(root, summary.root().revision(), "summary", Duration.ofMinutes(1))).orElseThrow();
        var permit = admitResolve(lease);
        assertEquals(ModelPhase.SUMMARY, permit.phase());
        var summaryRequest = resolver.resolve(permit);
        String summaryText = summaryRequest.history().get(0).text();
        assertTrue(summaryText.contains("Real expert answer"));
        assertTrue(summaryText.contains("Resource question"));
        assertTrue(summaryText.contains("Safety question"));
        assertFalse(summaryText.contains("LATE_USER_NOT_IN_I0"));
        assertEquals(1L, scalar("select m.message_seq from ai_chat_message m join ai_team_model_input i on i.source_message_id=m.id where i.id=?", permit.inputRef()));
        long summaryCutoff = scalar("select message_cutoff_seq from ai_team_model_input where id=?", permit.inputRef());
        assertTrue(summaryCutoff > 1L);
        assertEquals(0L, scalar("select count(*) from ai_chat_message where session_id=? and kind='CONSULTATION_REPLY' and message_seq>?",
                root.sessionId(), summaryCutoff));
        assertTrue(summaryCutoff < scalar("select last_message_seq from ai_chat_session where id=?", root.sessionId()));
        tx.executeWithoutResult(status -> {
            var w = em.find(AiTeamWorkItem.class, root.workItemId()); w.setCancellationGeneration(w.getCancellationGeneration() + 1);
        });
        assertThrows(TeamFailure.class, () -> resolver.resolve(permit));
    }
    private ModelPermit admitResolve(Lease lease) {
        var prepared = resolver.prepare(lease);
        var permit = execution.admitCall(new AdmitCall(lease, prepared.modelConfigurationRef(), prepared.inputRef(), prepared.inputDigest(),
                prepared.reservedTokens(), prepared.maxOutputTokens()));
        assertNull(jdbc.queryForObject("select root_cancellation_generation from ai_team_call where id=?", Long.class, permit.call().callId()));
        var request = resolver.resolve(permit); assertNotNull(request.fixedConfiguration()); assertFalse(request.history().isEmpty());
        assertEquals(prepared.inputDigest(), permit.inputDigest());
        assertEquals(prepared.inputRef(), permit.inputRef());
        assertEquals("fixture-model", request.fixedConfiguration().model());
        assertEquals("https://provider.invalid", request.fixedConfiguration().baseUrl());
        var wrongGeneration = new ModelPermit(permit.call(), permit.speaker(), permit.scope(), permit.lease(), permit.callRevision(),
                permit.reservation(), permit.modelConfigurationRef(), permit.inputRef(), permit.inputDigest(), permit.maxOutputTokens(),
                permit.deadlineAt(), permit.phase(), permit.sourcePlanningCallId(), permit.sourceDecisionDigest(), permit.rootCancellationGeneration() + 1);
        assertThrows(TeamFailure.class, () -> resolver.resolve(wrongGeneration));
        var wrongInput = new ModelPermit(permit.call(), permit.speaker(), permit.scope(), permit.lease(), permit.callRevision(),
                permit.reservation(), permit.modelConfigurationRef(), "another-phase-input", permit.inputDigest(), permit.maxOutputTokens(),
                permit.deadlineAt(), permit.phase(), permit.sourcePlanningCallId(), permit.sourceDecisionDigest(), permit.rootCancellationGeneration());
        assertThrows(TeamFailure.class, () -> resolver.resolve(wrongInput));
        var wrongSpeaker = new ModelPermit(permit.call(), new Speaker("forged-seat", permit.speaker().agentIdentityId()), permit.scope(),
                permit.lease(), permit.callRevision(), permit.reservation(), permit.modelConfigurationRef(), permit.inputRef(), permit.inputDigest(),
                permit.maxOutputTokens(), permit.deadlineAt(), permit.phase(), permit.sourcePlanningCallId(), permit.sourceDecisionDigest(),
                permit.rootCancellationGeneration());
        assertThrows(TeamFailure.class, () -> resolver.resolve(wrongSpeaker));
        assertEquals(request.fixedConfiguration(), resolver.resolve(permit).fixedConfiguration());
        if (permit.phase() == ModelPhase.EXPERT) {
            String context = request.history().get(0).text();
            assertTrue(context.contains("Synthetic root question"));
            assertFalse(context.contains("Real expert answer"), "Expert must not observe the other expert's already committed reply");
            long slot = scalar("select child_slot from ai_team_work_item where id=?", permit.call().run().work().workItemId());
            assertTrue(context.contains(slot == 1 ? "Resource question" : "Safety question"));
            assertFalse(context.contains(slot == 1 ? "Safety question" : "Resource question"));
        }
        assertEquals(100, request.maxOutputTokens()); return permit;
    }
    private long revision(WorkRef w) { return scalar("select revision from ai_team_work_item where id=?", w.workItemId()); }
    private long scalar(String sql, Object... args) { return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args)); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private String encode(Object v) { try { return json.writeValueAsString(v); } catch (Exception e) { throw new AssertionError(e); } }
    private static String sha(String v) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { throw new AssertionError(e); } }
    private FixedModelConfiguration configuration() {
        var c = new FixedModelConfiguration("openai", "fixture-model", "https://provider.invalid", "/v1/chat/completions", 0.2, 0.9,
                Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(20), 1, 100,
                new CredentialReference("synthetic", "v1"), "0".repeat(64));
        return new FixedModelConfiguration(c.provider(), c.model(), c.baseUrl(), c.chatCompletionsPath(), c.temperature(), c.topP(),
                c.connectTimeout(), c.readTimeout(), c.overallTimeout(), 1, 100, c.credential(), FixedModelConfigurationDigest.compute(c));
    }
}
