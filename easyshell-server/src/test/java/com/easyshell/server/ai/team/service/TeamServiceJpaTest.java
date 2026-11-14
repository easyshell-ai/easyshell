package com.easyshell.server.ai.team.service;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.entity.TeamTypes.*;
import com.easyshell.server.ai.team.repository.AiTeamReceptionOperationRepository;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.hibernate.cfg.Configuration;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real JPA/H2 service fixture: no ambient test transaction; each fixture transaction commits explicitly. */
class TeamServiceJpaTest {
    @TempDir Path directory;
    SessionFactory factory;
    EntityManager em;
    TransactionTemplate committed;
    TeamService service;
    TeamDigests digests;
    Authentication a, b;
    JpaTransactionManager manager;
    org.springframework.beans.factory.support.DefaultListableBeanFactory runtimeBeans;

    @BeforeEach void setup() throws Exception {
        var configuration = new Configuration();
        for (Class<?> type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class,
                AiTeamParticipant.class, AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class, AiTeamMessageMention.class,
                AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class)) {
            configuration.addAnnotatedClass(type);
        }
        configuration.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        configuration.setProperty("hibernate.connection.url", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        configuration.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        manager = new JpaTransactionManager(factory);
        manager.setJpaDialect(new org.springframework.orm.jpa.vendor.HibernateJpaDialect());
        committed = new TransactionTemplate(manager);
        em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var repositories = new JpaRepositoryFactory(em);
        var users = new LiteUserAccess(repositories.getRepository(UserRepository.class));
        var key = directory.resolve("key"); Files.write(key, new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var json = new ObjectMapper().findAndRegisterModules(); digests = new TeamDigests(json, key.toString(), 1);
        runtimeBeans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        service = new TeamService(em, users, new TeamFeaturePolicy(true), digests, new SensitiveDataFilter(), json,
                repositories.getRepository(AiTeamReceptionOperationRepository.class),
                repositories.getRepository(AiChatSessionRepository.class), new TeamCursor(json, digests), manager,
                new DefaultTeamTranscriptAppender(em, users, new SensitiveDataFilter(), json, new TeamFeaturePolicy(true)),
                runtimeBeans.getBeanProvider(ModelExecutionPolicy.class), runtimeBeans.getBeanProvider(TeamMessageAcceptedHook.class),
                runtimeBeans.getBeanProvider(ModelTeamRegistrationProvider.class), runtimeBeans.getBeanProvider(ModelTeamQualificationProvider.class));
        a = account("a"); b = account("b");
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    Authentication account(String name) {
        Long id = committed.execute(status -> {
            var user = new User(); user.setUsername(name); user.setPassword("fixture-only"); user.setStatus(1);
            em.persist(user); em.flush(); return user.getId();
        });
        return new UsernamePasswordAuthenticationToken(id, null, List.of());
    }

    com.easyshell.server.ai.team.vo.TeamViews.Reception create(String key) {
        var request = new TeamRequests.CreateSession(); request.setTitle("Team");
        return service.create(request, key, a);
    }

    TeamRequests.SendMessage message(String topic, String content) {
        var request = new TeamRequests.SendMessage(); request.setTopicId(topic); request.setContent(content);
        request.setExpectedTopicRevision("0"); return request;
    }

    @Test void committedSuccessChainUsesActualAuthorsSanitizesAndReplaysWithoutDuplication() {
        var created = create("create"); var s = created.sessionId(); var topic = created.result().topicId();
        assertEquals(created.receptionOperationId(), create("create").receptionOperationId());
        assertEquals(3, service.participants(s, b).size());
        var first = service.send(s, "first", message(topic, "password=private-value"), a);
        var request = message(topic, "reply"); request.setReplyToMessageId(first.result().messageId());
        var mention = new TeamRequests.Mention(); mention.setParticipantId(service.participants(s, b).get(0).id());
        mention.setPurpose(MentionPurpose.ADDRESS); request.setMentions(List.of(mention));
        var second = service.send(s, "second", request, b);
        assertEquals(second.receptionOperationId(), service.send(s, "second", request, b).receptionOperationId());
        assertThrows(TeamFailure.class, () -> service.send(s, "second", message(topic, "different"), b));
        var history = service.history(s, null, null, 20, b).items(); assertEquals(2, history.size());
        assertEquals(a.getPrincipal().toString(), history.get(0).sender().userId());
        assertEquals(b.getPrincipal().toString(), history.get(1).sender().userId());
        committed.executeWithoutResult(status -> {
            var firstStored = em.find(AiChatMessage.class, Long.valueOf(first.result().messageId()));
            var secondStored = em.find(AiChatMessage.class, Long.valueOf(second.result().messageId()));
            assertEquals(a.getPrincipal(), firstStored.getInitiatorUserId());
            assertEquals(b.getPrincipal(), secondStored.getInitiatorUserId());
            assertEquals(secondStored.getSenderUserId(), secondStored.getInitiatorUserId());
        });
        assertFalse(history.get(0).content().contains("private-value"));
        assertEquals(first.result().messageId(), history.get(1).replyToMessageId());
        assertEquals(1, history.get(1).mentions().size()); assertTrue(second.result().workItemIds().isEmpty());
        create("another");
        long identities = committed.execute(status -> em.createQuery("select count(i) from AiTeamIdentity i", Long.class).getSingleResult());
        assertEquals(3L, identities);
        boolean templatesAbsent = Boolean.TRUE.equals(committed.execute(status -> em.createQuery("select i from AiTeamIdentity i", AiTeamIdentity.class)
                .getResultList().stream().allMatch(identity -> identity.getTemplateRef() == null)));
        assertTrue(templatesAbsent);
    }

    @Test void paginationPinsBothWatermarksAndIncludesMaxSequence() {
        var created = create("create"); var s = created.sessionId(); var topic = created.result().topicId();
        service.send(s, "one", message(topic, "one"), a); service.send(s, "two", message(topic, "two"), a);
        var page = service.history(s, null, null, 1, a);
        var added = service.send(s, "three", message(topic, "three"), b);
        var older = service.history(s, null, page.nextCursor(), 1, b);
        assertEquals(page.snapshotCursor(), older.snapshotCursor()); assertEquals("one", older.items().get(0).content());
        assertTrue(service.events(s, null, older.snapshotCursor(), 200, b).items().stream()
                .anyMatch(event -> event.payload() instanceof com.easyshell.server.ai.team.vo.TeamViews.MessageCreated m
                        && m.messageId().equals(added.result().messageId())));
        committed.executeWithoutResult(status -> {
            var session = em.find(AiChatSession.class, s); session.setLastMessageSeq(Long.MAX_VALUE);
            // Explicit H2-only fixture mutation: production message columns are immutable.
            em.createNativeQuery("update ai_chat_message set message_seq = :seq where id = :id")
                    .setParameter("seq", Long.MAX_VALUE).setParameter("id", Long.valueOf(added.result().messageId())).executeUpdate();
        });
        assertEquals(Long.toString(Long.MAX_VALUE), service.history(s, null, null, 1, a).items().get(0).messageSeq());
    }

    @Test void sharedAppenderRollsBackMessageEventAndCountersWithCallerTransaction() {
        var created = create("rollback-create"); String s = created.sessionId(), topic = created.result().topicId();
        String receptionId = UUID.randomUUID().toString();
        committed.executeWithoutResult(status -> {
            var r = new AiTeamReceptionOperation(); var now = LocalDateTime.now(ZoneOffset.UTC);
            r.setId(receptionId); r.setSessionId(s); r.setRequesterUserId((Long) b.getPrincipal());
            r.setOperationType(OperationType.SEND_MESSAGE); r.setStatus(ReceptionStatus.ACCEPTED);
            r.setIdempotencyKeyDigest(digests.lookup("rollback")); r.setLookupDigestVersion(1);
            r.setRequestDigest("0".repeat(64)); r.setRequestDigestVersion(1); r.setCreatedAt(now); r.setUpdatedAt(now);
            r.setApplyDeadlineAt(now.plusMinutes(1)); r.setIdempotencyExpiresAt(now.plusHours(1)); em.persist(r);
        });
        var json = new ObjectMapper().findAndRegisterModules();
        var repositories = new JpaRepositoryFactory(em);
        var appender = new DefaultTeamTranscriptAppender(em, new LiteUserAccess(repositories.getRepository(UserRepository.class)),
                new SensitiveDataFilter(), json, new TeamFeaturePolicy(true));
        long before = committed.execute(status -> em.find(AiChatSession.class, s).getLastEventSeq());
        assertThrows(IllegalStateException.class, () -> committed.executeWithoutResult(status -> {
            // Caller lock protocol is explicit and ordered; appender does not acquire these locks.
            repositories.getRepository(AiChatSessionRepository.class).findByIdForUpdate(s).orElseThrow();
            em.find(AiTeamTopic.class, topic, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            repositories.getRepository(AiTeamReceptionOperationRepository.class).findBySessionIdAndIdForUpdate(s, receptionId).orElseThrow();
            appender.append(new TeamTranscriptAppender.MessageAppend(new TeamTranscriptAppender.Target(s, topic),
                    new TeamTranscriptAppender.UserText("password=rollback-secret"),
                    new TeamTranscriptAppender.UserSubmission(receptionId), List.of(), null));
            em.flush(); throw new IllegalStateException("rollback fixture");
        }));
        assertTrue(service.history(s, null, null, 20, a).items().isEmpty());
        long after = committed.execute(status -> em.find(AiChatSession.class, s).getLastEventSeq());
        assertEquals(before, after);
        assertEquals(ReceptionStatus.ACCEPTED, service.reception(s, receptionId, a).status());
    }

    @Test void queriesConvergeCommittedExpiredAcceptanceAndLateReplayNeverApplies() throws Exception {
        var created = create("create"); String s = created.sessionId(), topic = created.result().topicId();
        var request = message(topic, "never-applied");
        // Match canonical service fields without storing a recoverable raw request payload.
        record Fields(String topicId, String content, List<String> mentions, Long replyId, Long revision) {}
        for (String entry : List.of("by-id", "by-key", "by-send")) {
            String id = UUID.randomUUID().toString();
            committed.executeWithoutResult(status -> {
                var r = new AiTeamReceptionOperation(); var now = LocalDateTime.now(ZoneOffset.UTC);
                r.setId(id); r.setSessionId(s); r.setRequesterUserId((Long) a.getPrincipal());
                r.setOperationType(OperationType.SEND_MESSAGE); r.setStatus(ReceptionStatus.ACCEPTED);
                r.setIdempotencyKeyDigest(digests.lookup(entry)); r.setLookupDigestVersion(1); r.setRequestDigestVersion(1);
                r.setRequestDigest(digests.request("SEND_MESSAGE", s, new Fields(topic, "never-applied", List.of(), null, 0L), 1));
                r.setCreatedAt(now.minusMinutes(2)); r.setUpdatedAt(now); r.setApplyDeadlineAt(now.minusMinutes(1));
                r.setIdempotencyExpiresAt(now.plusHours(1)); em.persist(r);
            });
            var result = switch (entry) {
                case "by-id" -> service.reception(s, id, b);
                case "by-key" -> service.receptionByKey(s, OperationType.SEND_MESSAGE, entry, a);
                default -> service.send(s, entry, request, a);
            };
            assertEquals(ReceptionStatus.REJECTED, result.status());
            assertEquals("REQUEST_NOT_APPLIED_BEFORE_DEADLINE", result.error().reason());
            assertEquals(ReceptionStatus.REJECTED, service.send(s, entry, request, a).status());
        }
        assertTrue(service.history(s, null, null, 20, a).items().isEmpty());
    }

    record AgentFixture(String session, String topic, String work, String run, String call) {}

    AgentFixture agentFixture() {
        var created = create(UUID.randomUUID().toString()); String s = created.sessionId(), topic = created.result().topicId();
        String speaker = service.participants(s, a).stream().filter(p -> p.role() == ParticipantRole.COORDINATOR).findFirst().orElseThrow().id();
        return committed.execute(status -> {
            var now = LocalDateTime.now(ZoneOffset.UTC);
            var w = new AiTeamWorkItem(); w.setId(UUID.randomUUID().toString()); w.setSessionId(s); w.setTopicId(topic);
            w.setRootWorkItemId(w.getId()); w.setRecipientParticipantId(speaker); w.setCoordinatorParticipantId(speaker);
            w.setExecutionOwnerId(speaker); w.setInitiatorUserId((Long) b.getPrincipal()); w.setState(ExecutionState.RUNNING);
            w.setScopeSnapshotId(UUID.randomUUID().toString()); w.setScopeSchemaVersion(1); w.setScopeDigest("0".repeat(64));
            w.setScopeCapturedAt(now); w.setScopeSnapshotJson("{}"); w.setBudgetJson("{}");
            w.setMaxModelCalls(1L); w.setMaxTokens(100L); w.setMaxCalls(1L); w.setDeadlineAt(now.plusMinutes(5));
            w.setLeaseOwnerId("worker"); w.setLeaseExpiresAt(now.plusMinutes(5)); w.setFenceToken(1L);
            w.setCreatedAt(now); w.setUpdatedAt(now); em.persist(w);
            var r = new AiTeamRun(); r.setId(UUID.randomUUID().toString()); r.setSessionId(s); r.setTopicId(topic);
            r.setWorkItemId(w.getId()); r.setAttempt(1); r.setState(ExecutionState.RUNNING); r.setCreatedAt(now); r.setStartedAt(now);
            em.persist(r); w.setActiveRunId(r.getId());
            var c = new AiTeamCall(); c.setId(UUID.randomUUID().toString()); c.setSessionId(s); c.setTopicId(topic);
            c.setWorkItemId(w.getId()); c.setRunId(r.getId()); c.setCallKind(CallKind.MODEL); c.setStatus(CallStatus.RUNNING);
            c.setScopeSnapshotId(w.getScopeSnapshotId()); c.setAdmissionFence(1L); c.setSpeakerParticipantId(speaker);
            c.setSpeakerAgentIdentityId(em.find(AiTeamParticipant.class, speaker).getAgentIdentityId());
            c.setRequesterParticipantId(speaker); c.setRequestDigest("1".repeat(64)); c.setReservationId(UUID.randomUUID().toString());
            c.setReservedModelCalls(1L); c.setReservedTokens(100L); c.setSettlementState(SettlementState.RESERVED);
            c.setCreatedAt(now); c.setStartedAt(now); em.persist(c); em.flush();
            return new AgentFixture(s, topic, w.getId(), r.getId(), c.getId());
        });
    }

    TeamTranscriptAppender.AppendResult appendAgent(AgentFixture f) {
        return appendAgent(f, call -> {
            call.setSettlementState(SettlementState.SETTLED); call.setUsageStatus(UsageStatus.REPORTED);
        });
    }

    TeamTranscriptAppender.AppendResult appendAgent(AgentFixture f, java.util.function.Consumer<AiTeamCall> usage) {
        var repositories = new JpaRepositoryFactory(em);
        repositories.getRepository(AiChatSessionRepository.class).findByIdForUpdate(f.session()).orElseThrow();
        em.find(AiTeamTopic.class, f.topic(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        em.find(AiTeamWorkItem.class, f.work(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        em.find(AiTeamRun.class, f.run(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        var call = em.find(AiTeamCall.class, f.call(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        // Frozen B1 protocol: settle/flush the successful call while work and run remain RUNNING.
        call.setStatus(CallStatus.SUCCEEDED); call.setSettlementState(SettlementState.SETTLED);
        call.setSettledModelCalls(1L); call.setSettlementRevision(1L); call.setRevision(1L);
        usage.accept(call);
        call.setFinishedAt(LocalDateTime.now(ZoneOffset.UTC)); em.flush();
        var appender = new DefaultTeamTranscriptAppender(em, new LiteUserAccess(repositories.getRepository(UserRepository.class)),
                new SensitiveDataFilter(), new ObjectMapper().findAndRegisterModules(), new TeamFeaturePolicy(true));
        return appender.append(new TeamTranscriptAppender.MessageAppend(new TeamTranscriptAppender.Target(f.session(), f.topic()),
                new TeamTranscriptAppender.AgentResult("password=agent-secret"),
                new TeamTranscriptAppender.AgentRun(f.work(), f.run(), f.call(), 1, 1, "worker"), List.of(), null));
    }

    @Test void agentSuccessUsesLedgerSpeakerAndRejectsDuplicateCall() {
        var f = agentFixture(); var appended = committed.execute(status -> appendAgent(f));
        var history = service.history(f.session(), null, null, 20, a).items(); assertEquals(1, history.size());
        var m = history.get(0); assertEquals(ActorKind.AGENT, m.sender().kind());
        assertEquals(f.call(), m.provenance().callId()); assertEquals(f.run(), m.provenance().runId());
        assertEquals(appended.messageId(), m.id()); assertFalse(m.content().contains("agent-secret"));
        Long initiator = committed.execute(status -> em.find(AiChatMessage.class, Long.valueOf(m.id())).getInitiatorUserId());
        assertEquals(b.getPrincipal(), initiator);
        assertThrows(TeamFailure.class, () -> committed.execute(status -> appendAgent(f)));
        assertEquals(1, service.history(f.session(), null, null, 20, b).items().size());
    }

    @Test void agentAppendAndCallSettlementRollbackTogether() {
        var f = agentFixture();
        assertThrows(IllegalStateException.class, () -> committed.executeWithoutResult(status -> {
            appendAgent(f); em.flush(); throw new IllegalStateException("rollback agent fixture");
        }));
        assertTrue(service.history(f.session(), null, null, 20, a).items().isEmpty());
        CallStatus state = committed.execute(status -> em.find(AiTeamCall.class, f.call()).getStatus());
        assertEquals(CallStatus.RUNNING, state);
        assertTrue(service.events(f.session(), null, null, 200, a).items().stream()
                .noneMatch(e -> e.payload() instanceof com.easyshell.server.ai.team.vo.TeamViews.MessageCreated));
    }

    @Test void successfulAnswerWithUnknownTokensKeepsReservationAndAppends() {
        var f = agentFixture();
        committed.execute(status -> appendAgent(f, call -> {
            call.setSettlementState(SettlementState.RESERVED); call.setUsageStatus(UsageStatus.UNKNOWN);
            call.setSettledTokens(0L); call.setUsageJson("{\"status\":\"UNKNOWN\"}");
        }));
        assertEquals(1, service.history(f.session(), null, null, 20, b).items().size());
        committed.executeWithoutResult(status -> {
            var c = em.find(AiTeamCall.class, f.call());
            assertEquals(SettlementState.RESERVED, c.getSettlementState());
            assertEquals(UsageStatus.UNKNOWN, c.getUsageStatus());
            assertEquals(Long.valueOf(100), c.getReservedTokens());
            assertEquals(Long.valueOf(0), c.getSettledTokens());
        });
    }

    @Test void lifecycleBridgePersistsTypedLedgerEventsInCallerTransaction() {
        var f = agentFixture();
        committed.executeWithoutResult(status -> {
            var repositories = new JpaRepositoryFactory(em);
            repositories.getRepository(AiChatSessionRepository.class).findByIdForUpdate(f.session()).orElseThrow();
            em.find(AiTeamTopic.class, f.topic(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            var w = em.find(AiTeamWorkItem.class, f.work(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            var r = em.find(AiTeamRun.class, f.run(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            var c = em.find(AiTeamCall.class, f.call(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            var appender = new DefaultTeamTranscriptAppender(em, new LiteUserAccess(repositories.getRepository(UserRepository.class)),
                    new SensitiveDataFilter(), new ObjectMapper().findAndRegisterModules(), new TeamFeaturePolicy(true));
            new TeamExecutionLifecycleEvents(appender).append(w, r, c);
        });
        var events = service.events(f.session(), null, null, 200, b).items();
        assertEquals(List.of("work_item.changed", "run.changed", "call.changed"), events.stream()
                .map(com.easyshell.server.ai.team.vo.TeamViews.Event::type)
                .filter(type -> type.equals("work_item.changed") || type.equals("run.changed") || type.equals("call.changed")).toList());
        assertTrue(events.stream().filter(e -> e.type().equals("call.changed"))
                .allMatch(e -> e.actor().kind() == ActorKind.AGENT && e.actor().agentIdentityId() != null));
    }

    @Test void lifecycleCancellationUsesActualOtherUserAndExpiryUsesControlledSystemProducer() {
        var f = agentFixture();
        // The fixture's work initiator is B; use A's work provenance here so actual cancelling B cannot be inferred from it.
        committed.executeWithoutResult(status -> em.createNativeQuery("update ai_team_work_item set initiator_user_id = :actor where id = :id")
                .setParameter("actor", a.getPrincipal()).setParameter("id", f.work()).executeUpdate());
        lifecycle(f, new com.easyshell.server.ai.team.execution.TeamExecutionDependencies.UserLifecycleActor((Long) b.getPrincipal()),
                ExecutionOutcome.CANCELLED);
        var userEvent = service.events(f.session(), null, null, 200, a).items().stream()
                .filter(e -> e.type().equals("work_item.changed")).findFirst().orElseThrow();
        assertEquals(ActorKind.USER, userEvent.actor().kind());
        assertEquals(b.getPrincipal().toString(), userEvent.actor().userId());
        assertNull(userEvent.actor().participantId()); assertNull(userEvent.actor().producer());
        var systemFixture = agentFixture();
        lifecycle(systemFixture, new com.easyshell.server.ai.team.execution.TeamExecutionDependencies.SystemLifecycleActor(),
                ExecutionOutcome.FAILED);
        var systemEvent = service.events(systemFixture.session(), null, null, 200, a).items().stream()
                .filter(e -> e.type().equals("work_item.changed")).findFirst().orElseThrow();
        assertEquals(ActorKind.SYSTEM, systemEvent.actor().kind());
        assertEquals(Producer.ORCHESTRATOR, systemEvent.actor().producer()); assertNull(systemEvent.actor().userId());
        committed.executeWithoutResult(status -> em.find(User.class, (Long) b.getPrincipal()).setStatus(0));
        assertThrows(com.easyshell.server.common.exception.BusinessException.class, () -> lifecycle(f,
                new com.easyshell.server.ai.team.execution.TeamExecutionDependencies.UserLifecycleActor((Long) b.getPrincipal()),
                ExecutionOutcome.CANCELLED));
    }

    void lifecycle(AgentFixture f, com.easyshell.server.ai.team.execution.TeamExecutionDependencies.LifecycleActor actor,
                   ExecutionOutcome outcome) {
        committed.executeWithoutResult(status -> {
            var repositories = new JpaRepositoryFactory(em);
            repositories.getRepository(AiChatSessionRepository.class).findByIdForUpdate(f.session()).orElseThrow();
            em.find(AiTeamTopic.class, f.topic(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            var w = em.find(AiTeamWorkItem.class, f.work(), jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
            w.setState(ExecutionState.FINISHED); w.setOutcome(outcome); w.setRevision(w.getRevision() + 1);
            var appender = new DefaultTeamTranscriptAppender(em, new LiteUserAccess(repositories.getRepository(UserRepository.class)),
                    new SensitiveDataFilter(), new ObjectMapper().findAndRegisterModules(), new TeamFeaturePolicy(true));
            new TeamExecutionLifecycleEvents(appender).append(w, null, null, actor);
        });
    }

    @Test void rejectsInvalidUsageSettlementCombinationsAndUnknownRemoteCall() {
        List<java.util.function.Consumer<AiTeamCall>> cases = List.of(
                call -> { call.setSettlementState(SettlementState.SETTLED); call.setUsageStatus(UsageStatus.UNKNOWN); },
                call -> { call.setSettlementState(SettlementState.RESERVED); call.setUsageStatus(UsageStatus.REPORTED); },
                call -> { unknownUsage(call); call.setSettledModelCalls(0L); },
                call -> { unknownUsage(call); call.setSettledTokens(1L); },
                call -> { unknownUsage(call); call.setSettlementRevision(0L); },
                call -> { unknownUsage(call); call.setUsageJson(null); },
                call -> { unknownUsage(call); call.setStatus(CallStatus.UNKNOWN); call.setSettledModelCalls(0L); }
        );
        for (var invalid : cases) {
            var f = agentFixture();
            assertThrows(TeamFailure.class, () -> committed.execute(status -> appendAgent(f, invalid)));
            assertTrue(service.history(f.session(), null, null, 20, a).items().isEmpty());
        }
    }

    private static void unknownUsage(AiTeamCall call) {
        call.setSettlementState(SettlementState.RESERVED); call.setUsageStatus(UsageStatus.UNKNOWN);
        call.setUsageJson("{\"status\":\"UNKNOWN\"}"); call.setSettledTokens(0L);
    }

    @Test void enabledHookFailureRollsBackAppendButKeepsCommittedAcceptanceAndReplayDoesNotInvokeAgain() {
        var created = create("hook-failure-create"); String s = created.sessionId(), topic = created.result().topicId();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        runtimeBeans.registerSingleton("hook", (TeamMessageAcceptedHook) source -> {
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(b.getPrincipal(), Long.valueOf(source.actualUserId()));
            var persisted = em.find(AiChatMessage.class, Long.valueOf(source.sourceMessageId()));
            assertEquals(source.receptionOperationId(), persisted.getReceptionOperationId());
            assertEquals(source.messageCutoffSeq(), persisted.getMessageSeq().toString());
            calls.incrementAndGet(); throw new TeamFailure(409, "SNAPSHOT_FIXTURE_FAILED");
        });
        long eventHigh = committed.execute(status -> em.find(AiChatSession.class, s).getLastEventSeq());
        var request = message(topic, "rollback hook message");
        assertThrows(TeamFailure.class, () -> service.send(s, "hook-fail", request, b));
        assertEquals(1, calls.get()); assertTrue(service.history(s, null, null, 20, a).items().isEmpty());
        var reception = service.receptionByKey(s, OperationType.SEND_MESSAGE, "hook-fail", b);
        assertEquals(ReceptionStatus.ACCEPTED, reception.status());
        var events = service.events(s, null, null, 200, a).items();
        assertTrue(events.stream().noneMatch(e -> e.type().equals("message.created")));
        long after = committed.execute(status -> em.find(AiChatSession.class, s).getLastEventSeq());
        assertEquals(eventHigh + 1, after); // Only transaction A's ACCEPTED event survives.
        assertEquals(ReceptionStatus.ACCEPTED, service.send(s, "hook-fail", request, b).status());
        assertEquals(1, calls.get());
    }

    @Test void enabledHookReturnsWorkReferencesOnceAndDisabledPolicySkipsHook() {
        var created = create("hook-success-create"); String s = created.sessionId(), topic = created.result().topicId();
        var enabled = new java.util.concurrent.atomic.AtomicBoolean(false);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) enabled::get);
        runtimeBeans.registerSingleton("hook", (TeamMessageAcceptedHook) source -> {
            var persisted = em.find(AiChatMessage.class, Long.valueOf(source.sourceMessageId()));
            assertEquals(Long.valueOf(source.actualUserId()), persisted.getInitiatorUserId());
            assertEquals(persisted.getSenderUserId(), persisted.getInitiatorUserId());
            assertEquals(source.receptionOperationId(), persisted.getReceptionOperationId());
            calls.incrementAndGet(); return new TeamMessageAcceptedHook.AcceptedWork(List.of("fixture-work"));
        });
        assertTrue(service.send(s, "store", message(topic, "store"), a).result().workItemIds().isEmpty());
        assertEquals(0, calls.get()); enabled.set(true);
        var request = message(topic, "admit");
        assertEquals(List.of("fixture-work"), service.send(s, "admit", request, b).result().workItemIds());
        assertEquals(List.of("fixture-work"), service.send(s, "admit", request, b).result().workItemIds());
        assertEquals(1, calls.get());
    }

    @Test void enabledPolicyWithoutUniqueHookFailsClosed() {
        var created = create("hook-missing-create"); String s = created.sessionId(), topic = created.result().topicId();
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        assertThrows(TeamFailure.class, () -> service.send(s, "missing", message(topic, "missing"), a));
        assertTrue(service.history(s, null, null, 20, a).items().isEmpty());
        runtimeBeans.registerSingleton("one", (TeamMessageAcceptedHook) source -> new TeamMessageAcceptedHook.AcceptedWork(List.of("one")));
        runtimeBeans.registerSingleton("two", (TeamMessageAcceptedHook) source -> new TeamMessageAcceptedHook.AcceptedWork(List.of("two")));
        assertThrows(TeamFailure.class, () -> service.send(s, "ambiguous", message(topic, "ambiguous"), a));
        assertTrue(service.history(s, null, null, 20, a).items().isEmpty());
    }

    ModelTeamRegistrationProvider.CoordinatorRegistration modelDescriptor() {
        return new ModelTeamRegistrationProvider.CoordinatorRegistration("professional-coordinator-model-only-v1",
                "team.coordinator.model-only.v1", "team.coordinator.model-only.v1", "catalog-version-1", "Model coordinator");
    }

    @Test void modelRegistrationCreatesOneCoordinatorWithoutChangingStoreHistoryAndReplayIgnoresToggle() {
        var stored = create("store-before-toggle");
        var originalSeats = service.participants(stored.sessionId(), a);
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        runtimeBeans.registerSingleton("registration", (ModelTeamRegistrationProvider) () -> { calls.incrementAndGet(); return modelDescriptor(); });
        assertEquals(stored.receptionOperationId(), create("store-before-toggle").receptionOperationId());
        assertEquals(0, calls.get());
        var model = create("model-new");
        var seats = service.participants(model.sessionId(), b);
        assertEquals(1, seats.size()); assertEquals(ParticipantRole.COORDINATOR, seats.get(0).role());
        assertEquals("professional-coordinator-model-only-v1", seats.get(0).agentIdentityId());
        assertEquals(originalSeats, service.participants(stored.sessionId(), a));
        committed.executeWithoutResult(status -> {
            for (String registration : TeamService.PROFESSIONALS) {
                var identity = em.createQuery("select i from AiTeamIdentity i where i.registrationKey = :key", AiTeamIdentity.class)
                        .setParameter("key", registration).getSingleResult();
                assertNull(identity.getTemplateRef()); assertEquals(Long.valueOf(0), identity.getRevision());
            }
        });
        runtimeBeans.destroySingleton("registration");
        assertEquals(model.receptionOperationId(), create("model-new").receptionOperationId());
        assertThrows(TeamFailure.class, () -> create("model-missing-config"));
    }

    @Test void invalidDescriptorOrConflictingIdentityRejectsWithoutRepair() {
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        runtimeBeans.registerSingleton("registration", (ModelTeamRegistrationProvider) () ->
                new ModelTeamRegistrationProvider.CoordinatorRegistration("arbitrary", "team.coordinator.model-only.v1",
                        "team.coordinator.model-only.v1", "v1", "bad"));
        assertThrows(TeamFailure.class, () -> create("bad-descriptor"));
        runtimeBeans.destroySingleton("registration");
        runtimeBeans.registerSingleton("registration", (ModelTeamRegistrationProvider) this::modelDescriptor);
        committed.executeWithoutResult(status -> {
            var i = new AiTeamIdentity(); i.setId(modelDescriptor().identityId()); i.setRegistrationKey(modelDescriptor().registrationKey());
            i.setTemplateRef("wrong-template"); i.setKind(IdentityKind.PROFESSIONAL); i.setState(IdentityState.ACTIVE);
            i.setDisplayName(modelDescriptor().displayName()); i.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC)); em.persist(i);
        });
        assertThrows(TeamFailure.class, () -> create("identity-conflict"));
        String template = committed.execute(status -> em.find(AiTeamIdentity.class, modelDescriptor().identityId()).getTemplateRef());
        assertEquals("wrong-template", template);
        long sessions = committed.execute(status -> em.createQuery("select count(s) from AiChatSession s", Long.class).getSingleResult());
        assertEquals(0L, sessions);
    }

    @Test void sessionQualificationUsesRuntimeProviderWithoutGrantingExecution() {
        var stored = create("qualification-store");
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        runtimeBeans.registerSingleton("registration", (ModelTeamRegistrationProvider) this::modelDescriptor);
        var model = create("qualification-model");
        runtimeBeans.registerSingleton("qualification", (ModelTeamQualificationProvider) (session, actor) ->
                new ModelTeamQualificationProvider.Qualification(session.equals(model.sessionId()),
                        session.equals(model.sessionId()) ? "MODEL_READY" : "COORDINATOR_INELIGIBLE"));
        assertTrue(service.detail(model.sessionId(), b).qualification().conversationAvailable());
        assertFalse(service.detail(model.sessionId(), b).qualification().executionAvailable());
        assertFalse(service.detail(stored.sessionId(), b).qualification().conversationAvailable());
    }

    @Test void applyUsesActualJdbcReadCommittedAndSuspendsOuterRepeatableRead() {
        var created = create("isolation-create");
        var entered = new java.util.concurrent.atomic.AtomicInteger();
        runtimeBeans.registerSingleton("policy", (ModelExecutionPolicy) () -> true);
        runtimeBeans.registerSingleton("isolation-hook", (TeamMessageAcceptedHook) source -> {
            assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED, jdbcIsolation());
            assertEquals(Integer.valueOf(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED),
                    org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            entered.incrementAndGet();
            return new TeamMessageAcceptedHook.AcceptedWork(List.of("isolation-fixture-work"));
        });
        var outer = new TransactionTemplate(manager);
        outer.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        outer.executeWithoutResult(status -> {
            assertEquals(java.sql.Connection.TRANSACTION_REPEATABLE_READ, jdbcIsolation());
            var result = service.send(created.sessionId(), "isolation-send", message(created.result().topicId(), "isolation"), b);
            assertEquals(ReceptionStatus.APPLIED, result.status());
            assertEquals(java.sql.Connection.TRANSACTION_REPEATABLE_READ, jdbcIsolation());
            status.setRollbackOnly();
        });
        assertEquals(1, entered.get());
        assertEquals(1, service.history(created.sessionId(), null, null, 20, a).items().size());
    }

    @Test void consultationRosterIsFrozenOnlyForNewSessions() {
        var old = create("before-consult");
        runtimeBeans.registerSingleton("model-policy", (ModelExecutionPolicy) () -> true);
        runtimeBeans.registerSingleton("consult-policy", (ConsultationPolicy) () -> true);
        service.setConsultationPolicies(runtimeBeans.getBeanProvider(ConsultationPolicy.class));
        runtimeBeans.registerSingleton("roster", new ModelTeamRegistrationProvider() {
            public CoordinatorRegistration requireCoordinator() { return descriptor("coordinator"); }
            public Roster requireRoster(RuntimeMode mode) {
                assertEquals(RuntimeMode.CONSULTATION_V1, mode);
                return new Roster(mode, List.of(new RosterParticipant(descriptor("coordinator"), RosterRole.COORDINATOR),
                        new RosterParticipant(descriptor("operations"), RosterRole.OPERATIONS),
                        new RosterParticipant(descriptor("security"), RosterRole.SECURITY)));
            }
            private CoordinatorRegistration descriptor(String name) {
                String key = "team." + name + ".model-only.v1";
                return new CoordinatorRegistration("professional-" + name + "-model-only-v1", key, key, "v1", key);
            }
        });
        assertEquals(old.receptionOperationId(), create("before-consult").receptionOperationId());
        var created = create("consult-new");
        assertEquals(3, service.participants(created.sessionId(), b).size());
        assertEquals(1L, service.participants(created.sessionId(), b).stream().filter(p -> p.role() == ParticipantRole.COORDINATOR).count());
        committed.executeWithoutResult(status -> {
            assertEquals(RuntimeMode.ROOT_ONLY, em.find(AiChatSession.class, old.sessionId()).getRuntimeMode());
            assertEquals(RuntimeMode.CONSULTATION_V1, em.find(AiChatSession.class, created.sessionId()).getRuntimeMode());
        });
    }

    int jdbcIsolation() {
        return em.unwrap(org.hibernate.Session.class).doReturningWork(java.sql.Connection::getTransactionIsolation);
    }
}
