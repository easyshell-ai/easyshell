package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.team.dto.TeamRequests;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.repository.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.hibernate.cfg.Configuration;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionCommands.*;
import static com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;

/** Real JPA/committed transactions and ledger. Fake trusted catalogue; no provider or Spring scheduler. */
class TeamRuntimeJpaTest {
    @TempDir Path directory;
    SessionFactory factory;
    @AfterEach void close() { if (factory != null) factory.close(); }

    @Test void committedHookSnapshotPrepareBindResolveAndReload() throws Exception {
        var hibernate = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class,
                AiTeamParticipant.class, AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class,
                AiTeamMessageMention.class, AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class, AiTeamModelInput.class)) {
            hibernate.addAnnotatedClass(type);
        }
        hibernate.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        hibernate.setProperty("hibernate.connection.url", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        hibernate.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        hibernate.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = hibernate.buildSessionFactory();
        assertEquals(org.hibernate.resource.jdbc.spi.PhysicalConnectionHandlingMode.DELAYED_ACQUISITION_AND_HOLD,
                factory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                        .getSessionFactoryOptions().getPhysicalConnectionHandlingMode());
        var manager = new JpaTransactionManager(factory);
        manager.setJpaDialect(new HibernateJpaDialect());
        var tx = new TransactionTemplate(manager);
        EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        var repos = new JpaRepositoryFactory(em);
        var users = new LiteUserAccess(repos.getRepository(UserRepository.class));
        var json = new ObjectMapper().findAndRegisterModules();
        var filter = new SensitiveDataFilter();
        var feature = new TeamFeaturePolicy(true);
        var transcript = new DefaultTeamTranscriptAppender(em, users, filter, json, feature);
        Clock clock = Clock.systemUTC();
        var unsigned = new FixedModelConfiguration("openai", "gpt-4o", "https://example.test", "/v1/chat/completions",
                0.2, 0.9, Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(30), 1, 1000,
                new CredentialReference("fixture-ref", "fixture-version"), "0".repeat(64));
        var config = new FixedModelConfiguration(unsigned.provider(), unsigned.model(), unsigned.baseUrl(), unsigned.chatCompletionsPath(),
                unsigned.temperature(), unsigned.topP(), unsigned.connectTimeout(), unsigned.readTimeout(), unsigned.overallTimeout(),
                1, 1000, unsigned.credential(), FixedModelConfigurationDigest.compute(unsigned));
        var fakeCounter = new RuntimeTrustedCatalog.TokenCounter() {
            public String id() { return "fixture-counter-v1"; }
            public long upperBound(FixedModelConfiguration c, String system, List<TeamModelAdapter.Turn> turns) { return 200; }
        };
        var catalog = new FixedRuntimeTrustedCatalog(new RuntimeTrustedCatalog.Template(ProfessionalRegistration.TEMPLATE_REF,
                ProfessionalRegistration.TEMPLATE_VERSION, "You are a tool-free coordinator."), config,
                List.of(new FixedRuntimeTrustedCatalog.VerifiedCounter(c -> c.equals(config), fakeCounter)), fakeCounter.id(),
                ref -> ref.equals(config.credential()));
        var policy = new TeamRuntimePolicy(new TeamRuntimePolicy.Options(true, true, 10_000, 8000, 1000, Duration.ofSeconds(60)),
                em, users, catalog, clock);
        var inputs = new TeamRuntimeInputs(em, new JpaRuntimeInputStore(em), policy, catalog, filter, json, clock, manager);
        var execution = new DefaultTeamExecutionService(em, repos.getRepository(AiChatSessionRepository.class),
                repos.getRepository(AiTeamWorkItemRepository.class), repos.getRepository(AiTeamRunRepository.class),
                repos.getRepository(AiTeamCallRepository.class), users, policy, inputs,
                new TeamExecutionLifecycleEvents(transcript), transcript, json, clock, manager);
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("policy", policy);
        beans.registerSingleton("registration", new RuntimeModelTeamRegistrationProvider(policy, catalog));
        beans.registerSingleton("hook", new RuntimeTeamMessageAcceptedHook(em, policy, execution, inputs,
                (session, user) -> { // Test-only bounded fixture; main owns cross-session capacity locking.
                    long pending = em.createQuery("select count(w) from AiTeamWorkItem w where w.sessionId = :s", Long.class)
                            .setParameter("s", session).getSingleResult();
                    if (pending >= 1) throw new TeamFailure(409, "BACKLOG_FULL");
                }, clock, manager));
        var key = directory.resolve("key"); Files.write(key, new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var digests = new TeamDigests(json, key.toString(), 1);
        var service = new TeamService(em, users, feature, digests, filter, json,
                repos.getRepository(AiTeamReceptionOperationRepository.class), repos.getRepository(AiChatSessionRepository.class),
                new TeamCursor(json, digests), manager, transcript, beans.getBeanProvider(ModelExecutionPolicy.class),
                beans.getBeanProvider(TeamMessageAcceptedHook.class), beans.getBeanProvider(ModelTeamRegistrationProvider.class));
        Long userId = tx.execute(status -> {
            var user = new User(); user.setUsername("runtime-jpa"); user.setPassword("fixture-only"); user.setStatus(1);
            em.persist(user); em.flush(); return user.getId();
        });
        var auth = new UsernamePasswordAuthenticationToken(userId, null, List.of());
        var create = new TeamRequests.CreateSession(); create.setTitle("Runtime");
        var created = service.create(create, "runtime-create", auth);
        var send = new TeamRequests.SendMessage(); send.setTopicId(created.result().topicId());
        send.setExpectedTopicRevision("0"); send.setContent("Explain this request");
        var sent = service.send(created.sessionId(), "runtime-send", send, auth);
        assertEquals(1, sent.result().workItemIds().size());
        assertEquals(sent.result().workItemIds(), service.send(created.sessionId(), "runtime-send", send, auth).result().workItemIds());
        var work = new WorkRef(created.sessionId(), created.result().topicId(), sent.result().workItemIds().get(0));
        var lease = execution.claim(new Claim(work, 0, "fixture-worker", Duration.ofSeconds(30))).orElseThrow();
        var prepared = inputs.prepare(lease);
        var permit = execution.admitCall(new AdmitCall(lease, prepared.modelConfigurationRef(), prepared.inputRef(),
                prepared.inputDigest(), prepared.reservedTokens(), prepared.maxOutputTokens()));
        tx.executeWithoutResult(status -> {
            var call = em.find(AiTeamCall.class, permit.call().callId());
            assertEquals(prepared.inputRef(), call.getModelInputId());
            var snapshot = em.find(AiTeamModelInput.class, call.getModelInputId());
            assertEquals(Long.valueOf(sent.result().messageId()), snapshot.getSourceMessageId());
            assertEquals(200L, snapshot.getInputTokenCount());
        });
        // New bridge instance proves reconstruction comes from DB rather than a runtime memory map.
        var reloaded = new TeamRuntimeInputs(em, new JpaRuntimeInputStore(em), policy, catalog, filter, json, clock, manager);
        var request = reloaded.resolve(permit);
        assertEquals(config, request.fixedConfiguration());
        assertEquals("Explain this request", request.history().get(request.history().size() - 1).text());
        assertEquals(1000, request.maxOutputTokens());
        assertTrue(request.limits().timeout().compareTo(Duration.ofSeconds(30)) <= 0);

        // Capture fails AFTER admitWork. Even an internal caller catching the exception cannot commit
        // the USER message, QUEUED work or lifecycle events without their required snapshot.
        var rejectedGroup = service.create(create, "rollback-create", auth);
        String rejectedSession = rejectedGroup.sessionId(), rejectedTopic = rejectedGroup.result().topicId();
        long eventCount = tx.execute(status -> em.createQuery("select count(e) from AiTeamEvent e where e.sessionId = :s", Long.class)
                .setParameter("s", rejectedSession).getSingleResult());
        var oversizedCatalog = new FixedRuntimeTrustedCatalog(new RuntimeTrustedCatalog.Template(ProfessionalRegistration.TEMPLATE_REF,
                ProfessionalRegistration.TEMPLATE_VERSION, "x".repeat(64_001)), config,
                List.of(new FixedRuntimeTrustedCatalog.VerifiedCounter(c -> c.equals(config), fakeCounter)), fakeCounter.id(),
                ref -> ref.equals(config.credential()));
        var failingInputs = new TeamRuntimeInputs(em, new JpaRuntimeInputStore(em), policy, oversizedCatalog, filter, json, clock, manager);
        var failingHook = new RuntimeTeamMessageAcceptedHook(em, policy, execution, failingInputs,
                (session, user) -> { assertEquals(rejectedSession, session); }, clock, manager);
        assertThrows(org.springframework.transaction.UnexpectedRollbackException.class, () -> tx.executeWithoutResult(status -> {
            var reception = new AiTeamReceptionOperation(); reception.setId("caught-capture-reception");
            reception.setSessionId(rejectedSession); reception.setRequesterUserId(userId);
            reception.setOperationType(com.easyshell.server.ai.team.entity.TeamTypes.OperationType.SEND_MESSAGE);
            reception.setStatus(com.easyshell.server.ai.team.entity.TeamTypes.ReceptionStatus.ACCEPTED);
            reception.setIdempotencyKeyDigest("a".repeat(64)); reception.setLookupDigestVersion(1);
            reception.setRequestDigest("b".repeat(64)); reception.setRequestDigestVersion(1);
            var now = LocalDateTime.now(ZoneOffset.UTC); reception.setCreatedAt(now); reception.setUpdatedAt(now);
            reception.setApplyDeadlineAt(now.plusSeconds(30)); reception.setIdempotencyExpiresAt(now.plusHours(24));
            em.persist(reception);
            var appended = transcript.append(new TeamTranscriptAppender.MessageAppend(
                    new TeamTranscriptAppender.Target(rejectedSession, rejectedTopic),
                    new TeamTranscriptAppender.UserText("must roll back"),
                    new TeamTranscriptAppender.UserSubmission(reception.getId()), List.of(), null));
            var failure = assertThrows(TeamFailure.class, () -> failingHook.admitAndFreeze(
                    new TeamMessageAcceptedHook.AcceptedMessage(rejectedSession, rejectedTopic, reception.getId(),
                            appended.messageId(), appended.messageSeq(), userId)));
            assertEquals("INPUT_TOO_LARGE", failure.getMessage());
        }));
        tx.executeWithoutResult(status -> {
            for (String entity : List.of("AiChatMessage", "AiTeamWorkItem", "AiTeamModelInput")) {
                assertEquals(0L, em.createQuery("select count(x) from " + entity + " x where x.sessionId = :s", Long.class)
                        .setParameter("s", rejectedSession).getSingleResult(), entity);
            }
            assertNull(em.find(AiTeamReceptionOperation.class, "caught-capture-reception"));
            assertEquals(eventCount, em.createQuery("select count(e) from AiTeamEvent e where e.sessionId = :s", Long.class)
                    .setParameter("s", rejectedSession).getSingleResult());
        });
    }
}
