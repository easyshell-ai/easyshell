package com.easyshell.server.ai.team.execution;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionDependencies.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real Flyway guards, Hibernate dirty checking, repositories, appender and lifecycle bridge. */
class TeamExecutionFlywayJpaTest {
    private SessionFactory factory;
    private DefaultTeamExecutionService service;
    private TransactionTemplate tx;
    private JdbcTemplate jdbc;
    private DriverManagerDataSource source;
    private jakarta.persistence.EntityManager em;
    private TeamTranscriptAppender appender;
    private final Clock clock = new TickingClock();

    @BeforeEach void setup(TestInfo testInfo) {
        source = new DriverManagerDataSource("jdbc:h2:mem:execution_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        Flyway.configure().dataSource(source).load().migrate();
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','execution-user','fixture')");
        boolean consulting = testInfo.getTestMethod().orElseThrow().getName().equals("consultationAdmissionFreezesPlanBeforeCaptureInSameTransaction");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,runtime_mode) VALUES('s',1,'execution',0,?)",
                consulting ? "CONSULTATION_V1" : "ROOT_ONLY");
        jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,template_ref,state,display_name,created_at) VALUES('professional-coordinator-model-only-v1','PROFESSIONAL','team.coordinator.model-only.v1','team.coordinator.model-only.v1','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES('p','s','AGENT','professional-coordinator-model-only-v1','PROFESSIONAL','team.coordinator.model-only.v1','COORDINATOR','ACTIVE','Coordinator',CURRENT_TIMESTAMP)");
        jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('t','s','topic','p','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        jdbc.update("UPDATE ai_chat_session SET coordinator_participant_id='p',team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP WHERE id='s'");
        jdbc.update("INSERT INTO ai_team_reception_operation(id,session_id,requester_user_id,operation_type,idempotency_key_digest,lookup_digest_version,request_digest,request_digest_version,status,created_at,updated_at,idempotency_expires_at,apply_deadline_at) VALUES('reception','s',1,'SEND_MESSAGE','digest',1,'request',1,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,TIMESTAMP '2099-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00')");
        var configuration = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class,
                AiTeamParticipant.class, AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class,
                AiTeamMessageMention.class, AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class,
                AiTeamModelInput.class)) configuration.addAnnotatedClass(type);
        configuration.getProperties().put("hibernate.connection.datasource", source);
        configuration.setProperty("hibernate.hbm2ddl.auto", "none");
        // Native Hibernate bootstrap does not apply HibernateJpaVendorAdapter's connection mode.
        // HibernateJpaDialect can prepare/reset isolation only when release mode is ON_CLOSE.
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        assertEquals(org.hibernate.resource.jdbc.spi.PhysicalConnectionHandlingMode.DELAYED_ACQUISITION_AND_HOLD,
                factory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                        .getSessionFactoryOptions().getPhysicalConnectionHandlingMode());
        var manager = new JpaTransactionManager(factory);
        manager.setJpaDialect(new HibernateJpaDialect());
        tx = new TransactionTemplate(manager);
        em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var repositories = new JpaRepositoryFactory(em);
        var users = new LiteUserAccess(repositories.getRepository(UserRepository.class));
        var json = new ObjectMapper().findAndRegisterModules();
        appender = new DefaultTeamTranscriptAppender(em, users, new SensitiveDataFilter(), json, new TeamFeaturePolicy(true));
        Admission admission = new Admission() {
            public void requireEnabled() {}
            public Speaker requireCoordinator(AiChatSession session, AiTeamTopic topic, long user) {
                assertEquals(org.hibernate.ConnectionReleaseMode.ON_CLOSE,
                        em.unwrap(org.hibernate.engine.spi.SessionImplementor.class).getJdbcCoordinator()
                                .getLogicalConnection().getConnectionHandlingMode().getReleaseMode());
                em.unwrap(org.hibernate.Session.class).doWork(connection ->
                        assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation()));
                return new Speaker("p", "professional-coordinator-model-only-v1");
            }
            public BudgetLimits clamp(BudgetLimits requested) { return requested; }
        };
        service = new DefaultTeamExecutionService(em, repositories.getRepository(AiChatSessionRepository.class),
                repositories.getRepository(AiTeamWorkItemRepository.class), repositories.getRepository(AiTeamRunRepository.class),
                repositories.getRepository(AiTeamCallRepository.class), users, admission,
                (call, config, input, digest, tokens, output) -> { throw new AssertionError("No provider input admission in this fixture"); },
                new TeamExecutionLifecycleEvents(appender), appender, json, clock, manager);
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    private WorkView admit() {
        return tx.execute(status -> {
            var session = em.find(AiChatSession.class, "s", jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            em.find(AiTeamTopic.class, "t", jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            // Complete source fixture at INSERT: immutable USER provenance cannot be patched later.
            // V6 requires both actual sender and initiator to match the real reception requester.
            var message = new AiChatMessage();
            message.setSessionId("s"); message.setTopicId("t"); message.setRole("user"); message.setContent("question");
            message.setKind(com.easyshell.server.ai.team.entity.TeamTypes.MessageKind.TEXT);
            message.setSenderKind(com.easyshell.server.ai.team.entity.TeamTypes.ActorKind.USER);
            message.setSenderUserId(1L); message.setInitiatorUserId(1L); message.setSenderDisplayNameSnapshot("execution-user");
            message.setProvenanceType(com.easyshell.server.ai.team.entity.TeamTypes.ProvenanceType.USER_SUBMISSION);
            message.setReceptionOperationId("reception"); message.setPayloadSchemaVersion(1); message.setPayloadJson("{}");
            session.setLastMessageSeq(Math.incrementExact(session.getLastMessageSeq()));
            session.setMessageCount(Math.incrementExact(session.getMessageCount())); message.setMessageSeq(session.getLastMessageSeq());
            em.persist(message); em.flush();
            var work = service.admitWork(new AdmitWork("s", "t", message.getId().toString(), "reception", 0,
                    new Initiator("1", "127.0.0.1"), new BudgetLimits(4, 100, Instant.parse("2090-01-01T00:00:00Z"))));
            var reception = em.find(AiTeamReceptionOperation.class, "reception");
            reception.setStatus(com.easyshell.server.ai.team.entity.TeamTypes.ReceptionStatus.APPLIED);
            reception.setResultSchemaVersion(1); reception.setResultJson("{\"messageId\":\"" + message.getId() + "\",\"workItemIds\":[\"" + work.ref().workItemId() + "\"]}");
            return work;
        });
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void latestSchemaRequiresRealSnapshotBindingForSuccessfulCall(boolean unknownUsage) {
        success(unknownUsage);
    }

    private void success(boolean unknownUsage) {
        WorkView work = admit();
        Lease lease = service.claim(new Claim(work.ref(), work.revision(), "worker", Duration.ofMinutes(5))).orElseThrow();
        String callId = UUID.randomUUID().toString();
        // Seed a committed admitted request; no model/input adapter or provider is invoked.
        tx.execute(status -> {
            jdbc.update("UPDATE ai_team_work_item SET reserved_model_calls=1,reserved_tokens=100,calls_admitted_total=1 WHERE id=?", work.ref().workItemId());
            jdbc.update("INSERT INTO ai_team_model_input(id,session_id,topic_id,work_item_id,source_message_id,message_cutoff_seq,speaker_participant_id,speaker_agent_identity_id,template_ref,template_version,config_schema_version,config_json,input_schema_version,input_json,input_digest,config_digest,token_counter,input_token_count,max_input_tokens,max_output_tokens,timeout_millis,created_at) SELECT 'snapshot','s','t',?,id,message_seq,'p','professional-coordinator-model-only-v1','team.coordinator.model-only.v1','v1',1,'{}',1,'{}','digest','configdigest','fixture-counter',10,80,20,30000,CURRENT_TIMESTAMP FROM ai_chat_message WHERE session_id='s' AND provenance_type='USER_SUBMISSION'", work.ref().workItemId());
            String bindingColumn = ",model_input_id";
            String bindingValue = ",'snapshot'";
            jdbc.update("INSERT INTO ai_team_call(id,session_id,topic_id,work_item_id,run_id,call_kind,status,scope_snapshot_id,admission_fence,speaker_participant_id,speaker_agent_identity_id,requester_participant_id,request_digest,reservation_id,reserved_model_calls,reserved_tokens,settlement_state,usage_status,created_at,started_at" + bindingColumn + ") SELECT ?,'s','t',id,active_run_id,'MODEL','RUNNING',scope_snapshot_id,fence_token,'p','professional-coordinator-model-only-v1','p','digest','reservation',1,100,'RESERVED','UNKNOWN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP" + bindingValue + " FROM ai_team_work_item WHERE id=?", callId, work.ref().workItemId());
            return null;
        });
        var ref = new CallRef(lease.run(), callId);
        ModelResult answer = unknownUsage ? new AnswerUnknownUsage("answer") : new Answer("answer", new Usage(10, 20, true));
        assertEquals(com.easyshell.server.ai.team.entity.TeamTypes.ExecutionOutcome.COMPLETED,
                service.commitResult(new CommitResult(ref, lease, 0, answer)).outcome());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_chat_message WHERE call_id=?", Integer.class, callId));
        assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT status FROM ai_team_call WHERE id=?", String.class, callId));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_team_event WHERE type='call.changed'", Integer.class));
        assertEquals(unknownUsage ? "UNKNOWN" : "REPORTED", jdbc.queryForObject("SELECT usage_status FROM ai_team_call WHERE id=?", String.class, callId));
        assertEquals(unknownUsage ? 100L : 0L, jdbc.queryForObject("SELECT reserved_tokens FROM ai_team_work_item WHERE id=?", Long.class, work.ref().workItemId()));
        // Trigger is demonstrably active, so a second ticking finishedAt assignment would fail.
        assertThrows(Exception.class, () -> jdbc.update("UPDATE ai_team_call SET finished_at=DATEADD('SECOND',1,finished_at) WHERE id=?", callId));
    }

    @Test void mandatoryAdmissionParticipatesInCallerRollbackAndRejectsNoTransaction() {
        assertThrows(RuntimeException.class, () -> service.admitWork(new AdmitWork("s", "t", "1", "reception", 0,
                new Initiator("1", "127.0.0.1"), new BudgetLimits(1, 100, Instant.parse("2090-01-01T00:00:00Z")))));
        tx.execute(status -> { admit(); status.setRollbackOnly(); return null; });
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM ai_team_work_item", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM ai_chat_message", Integer.class));
    }

    @Test void consultationAdmissionFreezesPlanBeforeCaptureInSameTransaction() {
        tx.execute(status -> {
            var admitted = admit();
            em.flush();
            var root = em.find(com.easyshell.server.ai.team.entity.AiTeamWorkItem.class, admitted.ref().workItemId());
            assertEquals(com.easyshell.server.ai.team.entity.TeamTypes.ExecutionPlan.ONE_ROUND_TWO_EXPERTS, root.getExecutionPlan());
            assertEquals(com.easyshell.server.ai.team.entity.TeamTypes.CollaborationStage.PLANNING, root.getCollaborationStage());
            assertEquals(4L, root.getMaxModelCalls()); assertEquals(6L, root.getMaxCalls());
            assertEquals(1, root.getMaxDepth()); assertEquals(1, root.getMaxRounds()); assertEquals(2L, root.getMaxChildren());
            assertEquals(100L, root.getMaxTokens());
            // These are the immutable preconditions capturePlanning sees before this transaction commits.
            assertEquals("CONSULTATION_V1", jdbc.queryForObject("SELECT runtime_mode FROM ai_chat_session WHERE id='s'", String.class));
            status.setRollbackOnly(); return null;
        });
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM ai_team_work_item", Integer.class));
    }

    static final class TickingClock extends Clock {
        private final Instant origin = Instant.now();
        private final AtomicLong ticks = new AtomicLong();
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { if (!ZoneOffset.UTC.equals(zone)) throw new IllegalArgumentException(); return this; }
        public Instant instant() { return origin.plusMillis(ticks.getAndIncrement()); }
    }
}
