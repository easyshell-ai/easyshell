package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.team.entity.AiTeamIdentity;
import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import com.easyshell.server.ai.team.service.TeamFailure;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.hibernate.Session;
import org.hibernate.LockMode;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static com.easyshell.server.ai.team.entity.TeamTypes.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real H2/JPA, independently committed transactions and gate instances. No MySQL claim. */
class JpaTeamBacklogCapacityTest {
    SessionFactory factory;
    EntityManager em;
    JpaTransactionManager manager;
    TransactionTemplate tx;

    @BeforeEach void setup() {
        var configuration = new Configuration();
        for (var type : List.of(AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class, AiTeamWorkItem.class)) {
            configuration.addAnnotatedClass(type);
        }
        configuration.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        configuration.setProperty("hibernate.connection.url", "jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        configuration.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        configuration.setProperty("hibernate.connection.pool_size", "12");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        manager = new JpaTransactionManager(factory);
        manager.setJpaDialect(new HibernateJpaDialect());
        em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        tx = transaction(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            var identity = new AiTeamIdentity();
            identity.setId(ProfessionalRegistration.IDENTITY_ID);
            identity.setRegistrationKey(ProfessionalRegistration.REGISTRATION_KEY);
            identity.setTemplateRef(ProfessionalRegistration.TEMPLATE_REF);
            identity.setKind(IdentityKind.PROFESSIONAL); identity.setState(IdentityState.ACTIVE);
            identity.setDisplayName("Coordinator"); identity.setCreatedAt(LocalDateTime.now()); em.persist(identity);
            for (int i = 0; i < 8; i++) {
                var session = new AiChatSession(); session.setId("s" + i); session.setUserId(1L);
                session.setTitle("Capacity fixture"); session.setProvider("fixture"); em.persist(session);
            }
        });
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    @Test void requiresExistingWritableTransactionAndLockedSession() {
        var gate = gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1));
        assertThrows(IllegalTransactionStateException.class, () -> gate.requireCapacity("s0", 1));
        var readOnly = transaction(TransactionDefinition.ISOLATION_READ_COMMITTED); readOnly.setReadOnly(true);
        var failure = assertThrows(TeamFailure.class,
                () -> readOnly.executeWithoutResult(status -> gate.requireCapacity("s0", 1)));
        assertEquals("BACKLOG_WRITE_TRANSACTION_REQUIRED", failure.getMessage());
        assertReason("BACKLOG_SESSION_LOCK_REQUIRED", () -> gate.requireCapacity("s0", 1));
    }

    @Test void disabledAndUnsafeIsolationFailClosed() {
        assertReason("TEAM_EXECUTION_DISABLED", () -> gate(JpaTeamBacklogCapacity.Options.disabled()).requireCapacity("s0", 1));
        var repeatable = transaction(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var failure = assertThrows(TeamFailure.class, () -> repeatable.executeWithoutResult(status -> {
            lockSession("s0"); gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1)).requireCapacity("s0", 1);
        }));
        assertEquals("BACKLOG_READ_COMMITTED_REQUIRED", failure.getMessage());
    }

    @Test void transcriptSessionFlushPreservesDatabaseWriteLockAndAllowsAdmission() throws Exception {
        var competing = Executors.newSingleThreadExecutor();
        var attempted = new CountDownLatch(1);
        var gate = gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1));
        try {
            var contender = tx.execute(status -> {
                // Reproduce the repository query used by TeamService rather than find-with-lock.
                var session = em.createQuery("select s from AiChatSession s where s.id = :id", AiChatSession.class)
                        .setParameter("id", "s0").setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
                assertEquals(LockMode.PESSIMISTIC_WRITE, em.unwrap(Session.class).getCurrentLockMode(session));
                session.setLastMessageSeq(session.getLastMessageSeq() + 1);
                em.flush();
                assertEquals(LockMode.WRITE, em.unwrap(Session.class).getCurrentLockMode(session),
                        "Hibernate postUpdate changes metadata although the database row lock remains held");
                assertEquals(LockModeType.PESSIMISTIC_FORCE_INCREMENT, em.getLockMode(session));
                var future = competing.submit(() -> tx.executeWithoutResult(other -> {
                    attempted.countDown(); lockSession("s0");
                }));
                await(attempted);
                assertThrows(TimeoutException.class, () -> future.get(150, TimeUnit.MILLISECONDS));
                gate.requireCapacity("s0", 1);
                em.persist(work("after-transcript-flush", "s0", 1, ExecutionState.QUEUED));
                return future;
            });
            assertNotNull(contender); contender.get(10, TimeUnit.SECONDS);
            assertEquals(1L, countWorks());
        } finally {
            competing.shutdownNow(); assertTrue(competing.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void ordinaryReadWithoutDatabaseWriteLockStillFailsClosed() {
        assertReason("BACKLOG_SESSION_LOCK_REQUIRED", () -> {
            var session = em.find(AiChatSession.class, "s0");
            assertEquals(LockMode.READ, em.unwrap(Session.class).getCurrentLockMode(session));
            gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1)).requireCapacity("s0", 1);
        });
    }

    @Test void flushedUpdateConfirmsCurrentWriteLockWithoutClaimingHistoricalLockOrder() {
        tx.executeWithoutResult(status -> {
            // No downstream locks: this test deliberately makes no session-first history claim.
            var session = em.find(AiChatSession.class, "s0");
            session.setLastMessageSeq(session.getLastMessageSeq() + 1);
            em.flush();
            assertEquals(LockMode.WRITE, em.unwrap(Session.class).getCurrentLockMode(session));
            gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1)).requireCapacity("s0", 1);
        });
    }

    @Test void hardBoundsCannotBeDisabledByZeroNegativeOrExcessiveLimits() {
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 1, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 1, 1, 0));
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 1001, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 1, 10001, 1));
        assertThrows(IllegalArgumentException.class, () -> new JpaTeamBacklogCapacity.Options(true, 1, 1, 100001));
    }

    @Test void missingOrChangedCoordinatorIsNotCreatedOrRepaired() {
        tx.executeWithoutResult(status -> em.find(AiTeamIdentity.class, ProfessionalRegistration.IDENTITY_ID)
                .setState(IdentityState.UNAVAILABLE));
        assertLockedReason("BACKLOG_COORDINATOR_UNAVAILABLE");
        tx.executeWithoutResult(status -> em.remove(em.find(AiTeamIdentity.class, ProfessionalRegistration.IDENTITY_ID)));
        assertLockedReason("BACKLOG_COORDINATOR_UNAVAILABLE");
        assertEquals(0L, tx.execute(status -> em.createQuery("select count(i) from AiTeamIdentity i", Long.class).getSingleResult()).longValue());
    }

    @ParameterizedTest @EnumSource(ExecutionState.class)
    void everyNonterminalStateConsumesCapacityAndFinishedHistoryDoesNot(ExecutionState state) {
        tx.executeWithoutResult(status -> em.persist(work("prior", "s0", 1, state)));
        var gate = gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1));
        if (state == ExecutionState.FINISHED) {
            tx.executeWithoutResult(status -> { lockSession("s0"); gate.requireCapacity("s0", 1); });
        } else {
            var failure = assertThrows(TeamFailure.class, () -> tx.executeWithoutResult(status -> {
                lockSession("s0"); gate.requireCapacity("s0", 1);
            }));
            assertEquals("BACKLOG_SESSION_FULL", failure.getMessage());
        }
    }

    enum Dimension { SESSION, USER, GLOBAL }

    @ParameterizedTest @EnumSource(Dimension.class)
    void competingAdmissionsAcrossInstancesNeverExceedAnyDimension(Dimension dimension) throws Exception {
        var options = switch (dimension) {
            case SESSION -> new JpaTeamBacklogCapacity.Options(true, 2, 100, 100);
            case USER -> new JpaTeamBacklogCapacity.Options(true, 100, 2, 100);
            case GLOBAL -> new JpaTeamBacklogCapacity.Options(true, 100, 100, 2);
        };
        var pool = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        try {
            var futures = new java.util.ArrayList<Future<Boolean>>();
            for (int i = 0; i < 8; i++) {
                int candidate = i;
                futures.add(pool.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    String session = dimension == Dimension.SESSION ? "s0" : "s" + candidate;
                    long user = dimension == Dimension.USER ? 1 : candidate + 1;
                    try {
                        tx.executeWithoutResult(status -> {
                            lockSession(session);
                            // Establish a read before the mutex; a stale transaction snapshot would oversubscribe.
                            em.createQuery("select count(w) from AiTeamWorkItem w", Long.class).getSingleResult();
                            gate(options).requireCapacity(session, user);
                            em.persist(work("w" + candidate, session, user, ExecutionState.QUEUED));
                        });
                        return true;
                    } catch (TeamFailure full) {
                        assertEquals("BACKLOG_" + dimension + "_FULL", full.getMessage()); return false;
                    }
                }));
            }
            start.countDown();
            int admitted = 0;
            for (var future : futures) if (future.get(15, TimeUnit.SECONDS)) admitted++;
            assertEquals(2, admitted);
            assertEquals(2L, countWorks());
        } finally {
            pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void rejectionRollsBackUserAppendEvenIfCallerCatchesFailureAndCapacityReopensAfterFinish() {
        var gate = gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1));
        tx.executeWithoutResult(status -> em.persist(work("prior", "s0", 1, ExecutionState.RUNNING)));
        assertThrows(UnexpectedRollbackException.class, () -> tx.executeWithoutResult(status -> {
            lockSession("s0");
            var message = new AiChatMessage(); message.setSessionId("s0"); message.setRole("user");
            message.setContent("Must not commit without Work"); em.persist(message);
            assertThrows(TeamFailure.class, () -> gate.requireCapacity("s0", 1));
        }));
        assertEquals(0L, tx.execute(status -> em.createQuery("select count(m) from AiChatMessage m", Long.class).getSingleResult()).longValue());
        assertEquals(1L, countWorks());
        tx.executeWithoutResult(status -> em.find(AiTeamWorkItem.class, "prior").setState(ExecutionState.FINISHED));
        tx.executeWithoutResult(status -> {
            lockSession("s0"); gate.requireCapacity("s0", 1);
            em.persist(work("retry", "s0", 1, ExecutionState.QUEUED));
        });
        assertEquals(2L, countWorks());
    }

    @Test void mutexRemainsHeldUntilOuterTransactionCommits() throws Exception {
        var firstChecked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var options = new JpaTeamBacklogCapacity.Options(true, 10, 10, 1);
        try {
            var first = pool.submit(() -> tx.executeWithoutResult(status -> {
                lockSession("s0"); gate(options).requireCapacity("s0", 1); firstChecked.countDown();
                await(release); em.persist(work("first", "s0", 1, ExecutionState.QUEUED));
            }));
            assertTrue(firstChecked.await(5, TimeUnit.SECONDS));
            var second = pool.submit(() -> assertThrows(TeamFailure.class, () -> tx.executeWithoutResult(status -> {
                lockSession("s1"); secondStarted.countDown(); gate(options).requireCapacity("s1", 2);
            })));
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(150, TimeUnit.MILLISECONDS));
            release.countDown(); first.get(10, TimeUnit.SECONDS);
            assertEquals("BACKLOG_GLOBAL_FULL", second.get(10, TimeUnit.SECONDS).getMessage());
        } finally {
            release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private TransactionTemplate transaction(int isolation) {
        var template = new TransactionTemplate(manager); template.setIsolationLevel(isolation); template.setTimeout(10); return template;
    }
    private JpaTeamBacklogCapacity gate(JpaTeamBacklogCapacity.Options options) {
        return new JpaTeamBacklogCapacity(em, manager, options);
    }
    private void lockSession(String id) { em.find(AiChatSession.class, id, LockModeType.PESSIMISTIC_WRITE); }
    private long countWorks() {
        return tx.execute(status -> em.createQuery("select count(w) from AiTeamWorkItem w", Long.class).getSingleResult());
    }
    private void assertReason(String reason, Runnable action) {
        assertEquals(reason, assertThrows(TeamFailure.class, () -> tx.executeWithoutResult(status -> action.run())).getMessage());
    }
    private void assertLockedReason(String reason) {
        assertReason(reason, () -> { lockSession("s0"); gate(new JpaTeamBacklogCapacity.Options(true, 1, 1, 1)).requireCapacity("s0", 1); });
    }
    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
    }
    private static AiTeamWorkItem work(String id, String session, long user, ExecutionState state) {
        var work = new AiTeamWorkItem(); var now = LocalDateTime.now();
        work.setId(id); work.setSessionId(session); work.setTopicId("topic-" + session); work.setRootWorkItemId(id);
        work.setRecipientParticipantId("coordinator"); work.setCoordinatorParticipantId("coordinator");
        work.setExecutionOwnerId("coordinator"); work.setInitiatorUserId(user); work.setState(state);
        work.setScopeSnapshotId("scope-" + id); work.setScopeSchemaVersion(1); work.setScopeDigest("0".repeat(64));
        work.setScopeCapturedAt(now); work.setScopeSnapshotJson("{}"); work.setBudgetJson("{}");
        work.setMaxModelCalls(1L); work.setMaxCalls(1L); work.setMaxTokens(1000L);
        work.setDeadlineAt(now.plusMinutes(1)); work.setCreatedAt(now); work.setUpdatedAt(now); return work;
    }
}
