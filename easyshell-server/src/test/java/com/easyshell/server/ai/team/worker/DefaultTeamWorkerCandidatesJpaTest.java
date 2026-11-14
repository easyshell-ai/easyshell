package com.easyshell.server.ai.team.worker;

import com.easyshell.server.ai.model.entity.*;
import com.easyshell.server.ai.team.entity.*;
import com.easyshell.server.ai.team.execution.TeamExecutionTypes.*;
import com.easyshell.server.model.entity.User;
import jakarta.persistence.EntityManager;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real latest-Flyway H2/JPQL evidence. No Spring registration, provider, or execution service. */
class DefaultTeamWorkerCandidatesJpaTest {
    private static final Instant NOW = Instant.parse("2030-01-01T12:00:00Z");
    private SessionFactory factory;
    private JdbcTemplate jdbc;
    private TransactionTemplate committed;
    private DefaultTeamWorkerCandidates candidates;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:candidates_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        var flyway = Flyway.configure().dataSource(source).load();
        flyway.migrate();
        assertTrue(Arrays.stream(flyway.info().applied())
                .anyMatch(migration -> migration.getVersion() != null
                        && "1.2.7.1".equals(migration.getVersion().toString())));
        jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(1,1,'USER','active','fixture'),(2,0,'USER','disabled','fixture')");
        jdbc.update("INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at) VALUES('resource','HOST','host',1,'host','fixture',CURRENT_TIMESTAMP)");
        var configuration = new Configuration();
        for (var type : List.of(User.class, AiChatSession.class, AiChatMessage.class, AiTeamIdentity.class,
                AiTeamParticipant.class, AiTeamTopic.class, AiTeamReceptionOperation.class, AiTeamEvent.class,
                AiTeamMessageMention.class, AiTeamWorkItem.class, AiTeamRun.class, AiTeamCall.class,
                AiTeamModelInput.class)) configuration.addAnnotatedClass(type);
        configuration.getProperties().put("hibernate.connection.datasource", source);
        configuration.setProperty("hibernate.dialect", "org.hibernate.dialect.H2Dialect");
        configuration.setProperty("hibernate.hbm2ddl.auto", "none");
        configuration.setProperty("hibernate.connection.handling_mode", "DELAYED_ACQUISITION_AND_HOLD");
        factory = configuration.buildSessionFactory();
        assertEquals(org.hibernate.resource.jdbc.spi.PhysicalConnectionHandlingMode.DELAYED_ACQUISITION_AND_HOLD,
                factory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class)
                        .getSessionFactoryOptions().getPhysicalConnectionHandlingMode());
        var manager = new JpaTransactionManager(factory);
        manager.setDataSource(source);
        manager.setJpaDialect(new HibernateJpaDialect());
        committed = new TransactionTemplate(manager);
        EntityManager em = SharedEntityManagerCreator.createSharedEntityManager(factory);
        candidates = new DefaultTeamWorkerCandidates(em, Clock.fixed(NOW, ZoneOffset.UTC),
                new DefaultTeamWorkerCandidates.Qualification() {
                    public boolean enabled() { return true; }
                    public boolean eligible(AiChatSession session, AiTeamTopic topic, long userId) {
                        // SQL predicates are tested independently of the future central policy bridge.
                        return true;
                    }
                });
    }

    @AfterEach void close() { if (factory != null) factory.close(); }

    @Test void actualJpqlFiltersDisabledActorInactiveIdentityLegacyResourceAndRunning() {
        team("valid", true, false, true); work("valid", 1);
        team("disabled", true, false, true); work("disabled", 2);
        team("inactive", true, false, false); work("inactive", 1);
        team("legacy", false, false, true); work("legacy", 1);
        team("bound", true, true, true); work("bound", 1);
        team("running", true, false, true); work("running", 1); running("running");
        var rows = committed.execute(status -> candidates.queued(100));
        assertNotNull(rows);
        assertEquals(List.of("w-valid"), rows.stream().map(row -> row.work().workItemId()).toList());
    }

    @Test void actualJpqlOrdersThenAppliesRequestedOutputLimit() {
        team("b", true, false, true); work("b", 1);
        team("a", true, false, true); work("a", 1);
        assertEquals("w-a", committed.execute(status -> candidates.queued(1)).get(0).work().workItemId());
    }

    @Test void keysetRotatesAcrossTiedTimestampsAndRestartsWithoutLosingCandidates() {
        team("rotation", true, false, true);
        for (int i = 0; i < 101; i++) {
            String id = String.format("w-%03d", i);
            insertWork(id, "rotation", 1, id);
        }
        insertWork("w-101", "rotation", 1, "w-101");
        insertWork("w-000-expired", "rotation", 1, "w-000-expired", NOW.minusSeconds(1));
        var rotating = new DefaultTeamWorkerCandidates(SharedEntityManagerCreator.createSharedEntityManager(factory),
                Clock.fixed(NOW, ZoneOffset.UTC), new DefaultTeamWorkerCandidates.Qualification() {
                    public boolean enabled() { return true; }
                    public boolean eligible(AiChatSession session, AiTeamTopic topic, long userId) {
                        return ++checks > 101;
                    }
                    private int checks;
                });
        assertTrue(committed.execute(status -> rotating.queued(1)).isEmpty());
        // The cursor does not depend on the continued existence or eligibility of its boundary row.
        jdbc.update("UPDATE ai_team_work_item SET state='FINISHED',outcome='FAILED' WHERE id='w-099'");
        assertEquals("w-101", committed.execute(status -> rotating.queued(1)).get(0).work().workItemId());
        // A short exhausted page resets the cursor; a lost claim is retried after the next rotation.
        assertEquals("w-000", committed.execute(status -> rotating.queued(1)).get(0).work().workItemId());
        var restarted = new DefaultTeamWorkerCandidates(SharedEntityManagerCreator.createSharedEntityManager(factory),
                Clock.fixed(NOW, ZoneOffset.UTC), new DefaultTeamWorkerCandidates.Qualification() {
                    public boolean enabled() { return true; }
                    public boolean eligible(AiChatSession session, AiTeamTopic topic, long userId) { return true; }
                });
        assertEquals("w-000", committed.execute(status -> restarted.queued(1)).get(0).work().workItemId());
    }

    @Test void singleCandidateIsRetriedAfterLostClaim() {
        team("retry", true, false, true); work("retry", 1);
        assertEquals("w-retry", committed.execute(status -> candidates.queued(1)).get(0).work().workItemId());
        assertEquals("w-retry", committed.execute(status -> candidates.queued(1)).get(0).work().workItemId());
    }

    @Test void latestSchemaRejectsCrossSessionCoordinatorAndNonRootWithoutDisablingGuards() {
        team("a", true, false, true); work("a", 1);
        team("b", true, false, true);
        assertThrows(RuntimeException.class, () -> jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES('cross','s-a','cross','p-b','OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"));
        assertThrows(RuntimeException.class, () -> insertWork("invalid-root", "a", 1, "w-a"));
        assertEquals(List.of("w-a"), committed.execute(status -> candidates.queued(100)).stream()
                .map(row -> row.work().workItemId()).toList());
    }

    @Test void actualExpiryJpqlReturnsOnlyProvenReasonsAndNeverUserCancellation() {
        team("deadline", true, false, true); work("deadline", 1);
        // Deadlines are immutable: expired fixture is created expired, never rewritten.
        team("past", true, false, true);
        insertWork("w-past", "past", 1, "w-past", NOW.minusSeconds(10));
        team("lease", true, false, true); work("lease", 1); running("lease");
        jdbc.update("UPDATE ai_team_work_item SET lease_expires_at=? WHERE id='w-lease'", ts(NOW.minusSeconds(5)));
        team("archived", true, false, true); work("archived", 1);
        jdbc.update("UPDATE ai_chat_session SET archived_at=? WHERE id='s-archived'", ts(NOW.minusSeconds(20)));
        assertEquals(utc(NOW.minusSeconds(10)), storedTime("deadline_at", "w-past"));
        assertEquals(utc(NOW.minusSeconds(5)), storedTime("lease_expires_at", "w-lease"));
        var rows = committed.execute(status -> candidates.expired(100));
        assertEquals(List.of(StopReason.ARCHIVED, StopReason.DEADLINE_EXCEEDED, StopReason.LEASE_EXPIRED),
                rows.stream().map(TeamWorkerCandidates.Expired::reason).toList());
        assertEquals(List.of("w-archived", "w-past", "w-lease"),
                rows.stream().map(row -> row.work().workItemId()).toList());
    }

    @Test void committedRevisionChangeStopsOldLeaseAndAcceptsNewLeaseWithoutProvingRenewService() {
        team("live", true, false, true); work("live", 1); running("live");
        var ref = new RunRef(new WorkRef("s-live", "t-live", "w-live"), "r-live");
        var old = new Lease(ref, "worker", 1, 1, NOW.plusSeconds(30));
        assertEquals(TeamWorkerCandidates.Observation.CURRENT, observe(old));
        // Direct committed fixture update simulates a renewed ledger; this does NOT test stateService.renew.
        committed.executeWithoutResult(status -> jdbc.update("UPDATE ai_team_work_item SET revision=2,lease_expires_at=? WHERE id='w-live'", ts(NOW.plusSeconds(60))));
        var renewed = new Lease(ref, "worker", 1, 2, NOW.plusSeconds(60));
        assertEquals(TeamWorkerCandidates.Observation.STOPPED, observe(old));
        assertEquals(TeamWorkerCandidates.Observation.CURRENT, observe(renewed));
        assertEquals(2L, jdbc.queryForObject("SELECT revision FROM ai_team_work_item WHERE id='w-live'", Long.class));
        assertEquals(utc(NOW.plusSeconds(60)), storedTime("lease_expires_at", "w-live"));
        // Each observe call opens/closes its own transaction and persistence context. Repeating both
        // checks proves the projection is re-queried, rather than reusing a managed work entity.
        assertEquals(TeamWorkerCandidates.Observation.STOPPED, observe(old));
        assertEquals(TeamWorkerCandidates.Observation.CURRENT, observe(renewed));
        assertEquals(TeamWorkerCandidates.Observation.STOPPED,
                observe(new Lease(ref, "other-worker", 1, 2, renewed.expiresAt())));
        assertEquals(TeamWorkerCandidates.Observation.STOPPED,
                observe(new Lease(ref, "worker", 2, 2, renewed.expiresAt())));
        jdbc.update("UPDATE ai_team_work_item SET lease_expires_at=? WHERE id='w-live'", ts(NOW));
        assertEquals(utc(NOW), storedTime("lease_expires_at", "w-live"));
        assertEquals(TeamWorkerCandidates.Observation.STOPPED, observe(renewed));
    }

    @Test void futureDeadlineAndLeaseNeverBecomeExpiredCandidatesAtMappedUtcBoundary() {
        team("future", true, false, true); work("future", 1); running("future");
        assertTrue(committed.execute(status -> candidates.expired(100)).isEmpty());
        assertEquals(utc(NOW.plusSeconds(30)), storedTime("lease_expires_at", "w-future"));
        assertEquals(utc(NOW.plusSeconds(600)), storedTime("deadline_at", "w-future"));
        // Equality is expired; deadline remains in the future, so this is only a lease proof.
        jdbc.update("UPDATE ai_team_work_item SET lease_expires_at=? WHERE id='w-future'", ts(NOW));
        var expired=committed.execute(status -> candidates.expired(100));
        assertEquals(1,expired.size());
        assertEquals(StopReason.LEASE_EXPIRED,expired.get(0).reason());
    }

    private TeamWorkerCandidates.Observation observe(Lease lease) {
        return committed.execute(status -> candidates.observe(lease));
    }

    private void team(String key, boolean enabled, boolean bound, boolean activeIdentity) {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,resource_agent_id) VALUES(?,1,?,0,?)",
                "s-" + key, key, bound ? "resource" : null);
        jdbc.update("INSERT INTO ai_team_identity(id,kind,registration_key,state,display_name,created_at) VALUES(?,'PROFESSIONAL',?,?,?,CURRENT_TIMESTAMP)",
                "i-" + key, "fixture-" + key, activeIdentity ? "ACTIVE" : "UNAVAILABLE", key);
        jdbc.update("INSERT INTO ai_team_participant(id,session_id,kind,agent_identity_id,agent_identity_kind,template_ref,role,state,display_name_snapshot,joined_at) VALUES(?,?,'AGENT',?,'PROFESSIONAL','fixture-template','COORDINATOR','ACTIVE',?,CURRENT_TIMESTAMP)",
                "p-" + key, "s-" + key, "i-" + key, key);
        jdbc.update("INSERT INTO ai_team_topic(id,session_id,title,coordinator_participant_id,state,created_at,updated_at) VALUES(?,?,?,?,'OPEN',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "t-" + key, "s-" + key, key, "p-" + key);
        if (enabled) jdbc.update("UPDATE ai_chat_session SET coordinator_participant_id=?,team_schema_version=1,team_enabled_at=CURRENT_TIMESTAMP WHERE id=?",
                "p-" + key, "s-" + key);
    }

    private void work(String key, long actor) { insertWork("w-" + key, key, actor, "w-" + key); }
    private void insertWork(String id, String key, long actor, String root) {
        insertWork(id, key, actor, root, NOW.plusSeconds(600));
    }
    private void insertWork(String id, String key, long actor, String root, Instant deadline) {
        jdbc.update("INSERT INTO ai_team_work_item(id,session_id,topic_id,root_work_item_id,recipient_participant_id,coordinator_participant_id,execution_owner_id,initiator_user_id,state,scope_snapshot_id,scope_schema_version,scope_digest,scope_captured_at,scope_snapshot_json,budget_json,max_model_calls,max_tokens,max_calls,deadline_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,'QUEUED',?,1,'digest',?,'{}','{}',1,100,1,?,?,?)",
                id, "s-" + key, "t-" + key, root, "p-" + key, "p-" + key, "p-" + key, actor,
                "scope-" + id, ts(NOW.minusSeconds(60)), ts(deadline), ts(NOW.minusSeconds(60)), ts(NOW.minusSeconds(60)));
    }

    private void running(String key) {
        committed.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO ai_team_run(id,session_id,topic_id,work_item_id,attempt,state,created_at,started_at) VALUES(?,?,?,?,1,'RUNNING',?,?)",
                    "r-" + key, "s-" + key, "t-" + key, "w-" + key, ts(NOW), ts(NOW));
            jdbc.update("UPDATE ai_team_work_item SET state='RUNNING',active_run_id=?,lease_owner_id='worker',lease_expires_at=?,fence_token=1,revision=1 WHERE id=?",
                    "r-" + key, ts(NOW.plusSeconds(30)), "w-" + key);
        });
    }

    private LocalDateTime storedTime(String column, String workId) {
        // Column is a fixed fixture constant, not user input. JDBC 4.2 avoids default-zone Timestamp conversion.
        return jdbc.queryForObject("SELECT " + column + " FROM ai_team_work_item WHERE id=?",
                (rs, row) -> rs.getObject(1, LocalDateTime.class), workId);
    }

    private static LocalDateTime utc(Instant value) { return LocalDateTime.ofInstant(value, ZoneOffset.UTC); }

    // Schema DATETIME columns and the production query clock use UTC LocalDateTime. Timestamp.from
    // binds through the JVM default zone in JDBC, shifting fixture deadlines on non-UTC machines.
    private static LocalDateTime ts(Instant value) { return utc(value); }
}
