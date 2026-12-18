package com.easyshell.server.ai.usage;

import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.easyshell.server.ai.usage.ActualUsageRecorder.*;

class JdbcActualUsageRecorderTest {
    private static final String SNAPSHOT = "{\"prompt\": \"café ☕\"}";
    private static final Request REQUEST = new Request(7, "Run", 3, 1, SNAPSHOT);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate jdbc;
    private ActualUsageRecorder recorder;
    private DataSource dataSource;
    private final Instant start = Instant.parse("2026-11-01T00:00:00Z");

    @Configuration @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        @Bean DataSourceTransactionManager transactionManager(DataSource ds) { return new DataSourceTransactionManager(ds); }
        @Bean JdbcActualUsageRecorder recorder(DataSource ds) { return new JdbcActualUsageRecorder(new JdbcTemplate(ds)); }
    }

    @BeforeEach void setup() {
        dataSource = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        context.registerBean(DataSource.class, () -> dataSource);
        context.register(Config.class);
        context.refresh();
        recorder = context.getBean(ActualUsageRecorder.class);
    }

    @AfterEach void close() { context.close(); }

    private void startTurn() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('session',7,'test',0)");
        jdbc.update("""
                INSERT INTO ai_chat_turn(id,session_id,user_id,status,active_run_id)
                VALUES('Turn','session',7,'RUNNING','Run')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('Run','Turn','session',1,'RUNNING')
                """);
    }

    private Observation observation(Outcome outcome, Long input, Long output) {
        return new Observation("chat:stable", "session", "agent", "provider", "model", start, outcome, input, output);
    }
    private String outcome() { return jdbc.queryForObject("SELECT outcome FROM ai_chat_actual_usage", String.class); }

    private void assertNoAdmission() {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_actual_usage", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_request_evidence", Integer.class));
    }

    @Test void admissionFailsClosedWithoutAnImplementation() {
        ActualUsageRecorder legacy = observation -> fail("Must not record usage alone");
        assertThrows(IllegalStateException.class, () -> legacy.admit(observation(Outcome.RUNNING, null, null), REQUEST));
    }

    @Test void admissionAndFirstChunkSurviveCallerRollback() {
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        var caller = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        caller.executeWithoutResult(status -> {
            recorder.admit(running, REQUEST);
            status.setRollbackOnly();
        });
        assertEquals("RUNNING", outcome());
        recorder.received("chat:Stable");
        assertEquals(SNAPSHOT, jdbc.queryForObject("""
                SELECT snapshot_json FROM ai_chat_request_evidence
                WHERE invocation_id='chat:stable' AND session_id='session' AND actor_id=7
                  AND run_id='Run' AND turn_id='Turn' AND attempt_no=1 AND iteration_no=3 AND retry_no=1
                  AND snapshot_sha256='123d83516fc22600c276520d7f17f6fa167f4e97c29b0c007444a61292461d7b'
                  AND response_received=FALSE
                """, String.class));
        caller.executeWithoutResult(status -> {
            recorder.received(running.invocationId());
            status.setRollbackOnly();
        });
        assertTrue(jdbc.queryForObject("SELECT response_received FROM ai_chat_request_evidence", Boolean.class));
        recorder.record(observation(Outcome.UNKNOWN, null, null));
        recorder.received(running.invocationId());
        assertTrue(jdbc.queryForObject("SELECT response_received FROM ai_chat_request_evidence", Boolean.class));
        assertEquals("UNKNOWN", outcome());
    }

    @Test void evidenceInsertFailureRollsBackUsage() {
        startTurn();
        jdbc.execute("ALTER TABLE ai_chat_request_evidence ADD CONSTRAINT reject_test_request CHECK (iteration_no<>3)");
        assertThrows(DataIntegrityViolationException.class,
                () -> recorder.admit(observation(Outcome.RUNNING, null, null), REQUEST));
        assertNoAdmission();
    }

    @Test void sharedSessionAdmissionUsesTheExecutingActorRatherThanTheSessionCreator() {
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        var other = new Request(8, "Run", 1, 0, SNAPSHOT);
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, other));
        jdbc.update("UPDATE ai_chat_turn SET user_id=8");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        assertNoAdmission();
        recorder.admit(running, other);
        assertEquals(8L, jdbc.queryForObject("SELECT actor_id FROM ai_chat_request_evidence", Long.class));
    }

    @Test void admissionRejectsCaseAliasesEvenWithCaseInsensitiveAttemptKeys() {
        for (String column : new String[]{"run_id", "session_id", "turn_id"})
            jdbc.execute("ALTER TABLE ai_chat_run_attempt ALTER COLUMN " + column + " VARCHAR_IGNORECASE(64) NOT NULL");
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        var alias = new Observation("chat:stable", "Session", "agent", "provider", "model", start, Outcome.RUNNING, null, null);
        assertThrows(IllegalStateException.class, () -> recorder.admit(alias, REQUEST));
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, new Request(7, "run", 1, 0, SNAPSHOT)));
        jdbc.update("UPDATE ai_chat_run_attempt SET session_id='Session'");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        jdbc.update("UPDATE ai_chat_run_attempt SET session_id='session',turn_id='turn'");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        assertNoAdmission();
    }

    @Test void admissionFollowsOnlyTheActiveRunningResumeAttempt() {
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        var resumed = new Request(7, "Resume", 1, 0, SNAPSHOT);
        jdbc.update("UPDATE ai_chat_turn SET status='RESUMING'");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',active_run_id='Resume'");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        jdbc.update("UPDATE ai_chat_run_attempt SET status='SUSPENDED'");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)
                VALUES('Resume','Turn','session',2,'RESUMING')
                """);
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, resumed));
        assertNoAdmission();
        jdbc.update("UPDATE ai_chat_run_attempt SET status='RUNNING' WHERE run_id='Resume'");
        recorder.admit(running, resumed);
        assertEquals(2, jdbc.queryForObject("""
                SELECT attempt_no FROM ai_chat_request_evidence WHERE run_id='Resume' AND turn_id='Turn'
                """, Integer.class));
    }

    @Test void admissionNeverReusesAnInvocationOrChangesItsEvidence() {
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        assertThrows(IllegalArgumentException.class, () -> recorder.admit(observation(Outcome.UNKNOWN, null, null), REQUEST));
        recorder.admit(running, REQUEST);
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        recorder.record(observation(Outcome.REPORTED, 1L, 2L));
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, new Request(7, "Run", 4, 0, "{}")));
        assertEquals("REPORTED", outcome());
        assertEquals(SNAPSHOT, jdbc.queryForObject("SELECT snapshot_json FROM ai_chat_request_evidence", String.class));
    }

    @Test void deletedSessionCannotRegainEvidenceFromLateCallbacks() {
        startTurn();
        var running = observation(Outcome.RUNNING, null, null);
        recorder.admit(running, REQUEST);
        jdbc.update("DELETE FROM ai_chat_session WHERE id='session'");
        var fresh = new Observation("chat:new", "session", "agent", "provider", "model", start, Outcome.RUNNING, null, null);
        assertThrows(IllegalStateException.class, () -> recorder.admit(fresh, REQUEST));
        recorder.received(running.invocationId());
        recorder.record(observation(Outcome.UNKNOWN, null, null));
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('session',7,'replacement',0)");
        assertThrows(IllegalStateException.class, () -> recorder.admit(running, REQUEST));
        recorder.received(running.invocationId());
        assertEquals("UNKNOWN", outcome());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_request_evidence", Integer.class));
    }

    @Test void lifecycleIsDurableIdempotentAndRejectsConflicts() {
        recorder.record(observation(Outcome.RUNNING, null, null));
        recorder.record(observation(Outcome.UNKNOWN, null, null));
        assertEquals("UNKNOWN", outcome());
        recorder.record(observation(Outcome.REPORTED, 7L, 5L));
        recorder.record(observation(Outcome.REPORTED, 7L, 5L));
        recorder.record(observation(Outcome.RUNNING, null, null));
        assertEquals("REPORTED", outcome());
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_chat_actual_usage", Integer.class));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.REPORTED, 8L, 5L)));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.NOT_SENT, null, null)));
        assertThrows(IllegalStateException.class, () -> recorder.record(new Observation("chat:stable", "other", "agent",
                "provider", "model", start, Outcome.REPORTED, 7L, 5L)));
    }

    @Test void observationSurvivesCallerRollback() {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(status -> {
            recorder.record(observation(Outcome.UNKNOWN, null, null));
            status.setRollbackOnly();
        });
        assertEquals("UNKNOWN", outcome());
    }

    @Test void concurrentDuplicatesAreOneRow() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        try {
            var futures = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < 12; i++) futures.add(pool.submit(() -> recorder.record(observation(Outcome.REPORTED, 7L, 5L))));
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM ai_chat_actual_usage", Integer.class));
        } finally { pool.shutdownNow(); }
    }

    @Test void schemaRejectsInvalidUsageEvenWithoutRecorder() {
        for (String values : new String[]{"'REPORTED',NULL,0", "'UNKNOWN',0,0", "'RUNNING',1,NULL",
                "'INVALID',NULL,NULL", "'REPORTED',-1,0", "'REPORTED',9223372036854775807,1"}) {
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO ai_chat_actual_usage"
                    + "(invocation_id,session_id,started_at,outcome,input_tokens,output_tokens) "
                    + "VALUES('invalid','s',CURRENT_TIMESTAMP," + values + ")"));
        }
        assertThrows(IllegalArgumentException.class, () -> new Observation("team:call", "s", null, null, null,
                start, Outcome.UNKNOWN, null, null));
        recorder.record(observation(Outcome.NOT_SENT, null, null));
        assertThrows(IllegalStateException.class, () -> recorder.record(observation(Outcome.REPORTED, 1L, 1L)));
    }
}
