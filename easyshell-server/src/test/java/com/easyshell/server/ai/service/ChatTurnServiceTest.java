package com.easyshell.server.ai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("Chat turn is the single user-visible lifecycle")
class ChatTurnServiceTest {
    private JdbcTemplate jdbc;
    private ChatTurnService service;
    private ApplicationEventPublisher events;

    @BeforeEach
    void setup() {
        String name = "chat_turn_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V1_2_60__chat_turn_state.sql"))
                .execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE ai_chat_continuation (
                  id VARCHAR(64) PRIMARY KEY, session_id VARCHAR(64) NOT NULL,
                  wait_kind VARCHAR(24) NOT NULL, wait_ref VARCHAR(64) NOT NULL,
                  state VARCHAR(16) NOT NULL, created_at TIMESTAMP(6) NOT NULL)""");
        jdbc.execute("""
                CREATE TABLE ai_chat_run_snapshot (
                  run_id VARCHAR(64) PRIMARY KEY, session_id VARCHAR(64) NOT NULL,
                  status VARCHAR(32) NOT NULL, finished BOOLEAN NOT NULL,
                  run_order BIGINT NOT NULL, latest_sequence BIGINT NOT NULL DEFAULT 1,
                  created_at TIMESTAMP(6) NOT NULL)""");
        events = mock(ApplicationEventPublisher.class);
        service = new ChatTurnService(jdbc, new DataSourceTransactionManager(dataSource), events);
    }

    @Test
    void newUserTurnCreatesRunningTurnAndAttempt() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("RUNNING");
        assertThat(turn.activeRunId()).isEqualTo("run-1");
        assertThat(service.attempts(turn.id())).singleElement()
                .satisfies(attempt -> {
                    assertThat(attempt.runId()).isEqualTo("run-1");
                    assertThat(attempt.attemptNo()).isEqualTo(1);
                    assertThat(attempt.status()).isEqualTo("RUNNING");
                });
        verify(events, atLeastOnce()).publishEvent(any(ChatTurnChangedEvent.class));
    }

    @Test
    void approvalWaitSuspendsAttemptAndResumeKeepsOneTurn() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "RISK_CONFIRMATION", "task-high", "WAITING");
        snapshot("chat", "run-1", "WAITING_INPUT", false, 1);

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        var waiting = service.current("chat");
        assertThat(waiting.status()).isEqualTo("WAITING_APPROVAL");
        assertThat(waiting.approvalTaskId()).isEqualTo("task-high");

        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);
        var resumed = service.current("chat");
        assertThat(resumed.id()).isEqualTo(waiting.id());
        assertThat(resumed.status()).isEqualTo("RUNNING");
        assertThat(resumed.activeRunId()).isEqualTo("run-2");
        assertThat(resumed.approvalTaskId()).isNull();

        // The suspended run's terminal event must not overwrite the resumed attempt.
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.current("chat").activeRunId()).isEqualTo("run-2");

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));
        var completed = service.current("chat");
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.finishedAt()).isNotNull();
        assertThat(service.attempts(completed.id()))
                .extracting(ChatTurnService.Attempt::status)
                .containsExactly("SUSPENDED", "COMPLETED");
    }

    @Test
    void newUserMessageCancelsTheWaitingTurnAndStartsANewOne() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "QUESTION", "q1", "WAITING");
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        var first = service.current("chat");

        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", true);

        var second = service.current("chat");
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(second.status()).isEqualTo("RUNNING");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_turn WHERE id=?",
                String.class, first.id())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM ai_chat_run_attempt WHERE run_id=?",
                String.class, "run-1")).isEqualTo("CANCELLED");
    }

    @Test
    void waitingInputWithoutAnActiveContinuationFailsInsteadOfStayingWaiting() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        snapshot("chat", "run-1", "WAITING_INPUT", false, 1);

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("FAILED");
        assertThat(turn.lastError()).isEqualTo("WAITING_WITHOUT_CONTINUATION");
    }

    @Test
    void scheduledReconcileClosesAWaitWhoseContinuationExpired() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "QUESTION", "q1", "WAITING");
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));
        jdbc.update("UPDATE ai_chat_continuation SET state='EXPIRED' WHERE session_id='chat'");

        service.reconcile();

        var turn = service.current("chat");
        assertThat(turn.status()).isEqualTo("CANCELLED");
        assertThat(turn.lastError()).isEqualTo("WAIT_EXPIRED");
    }

    @Test
    void resumeStartedBeforeTheOldRunFinalizerLeavesTheOldAttemptSuspended() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        continuation("chat", "RISK_CONFIRMATION", "task-high", "READY");

        // Auto-approval resumes before run-1 publishes WAITING_INPUT.
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);
        service.onRunEnded(new ChatRunEndedEvent("chat", "run-1", "WAITING_INPUT", false, true));

        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.attempts(service.current("chat").id()))
                .extracting(ChatTurnService.Attempt::status)
                .containsExactly("SUSPENDED", "RUNNING");

        service.onRunEnded(new ChatRunEndedEvent("chat", "run-2", "COMPLETED", false, false));
        assertThat(service.current("chat").status()).isEqualTo("COMPLETED");
    }

    @Test
    void markRunFailedOnlyAffectsTheOwningAttempt() {
        service.onRunStarted("chat", 9L, "run-1", "auth", "runtime", true);
        service.onRunStarted("chat", 9L, "run-2", "auth", "runtime", false);

        service.markRunFailed("chat", "run-1", "STALE");

        assertThat(service.current("chat").status()).isEqualTo("RUNNING");
        assertThat(service.current("chat").activeRunId()).isEqualTo("run-2");
    }

    private void continuation(String session, String kind, String ref, String state) {
        jdbc.update("INSERT INTO ai_chat_continuation(id,session_id,wait_kind,wait_ref,state,created_at) "
                + "VALUES(?,?,?,?,?,NOW(6))", "c-" + UUID.randomUUID(), session, kind, ref, state);
    }

    private void snapshot(String session, String runId, String status, boolean finished, long order) {
        jdbc.update("INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,finished,run_order,created_at) "
                + "VALUES(?,?,?,?,?,NOW(6))", runId, session, status, finished, order);
    }
}
