package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.AiMessageContextRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestAttemptStoreTest {
    private JdbcTemplate jdbc;
    private RequestAttemptStore store;

    @BeforeEach void setup() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        store = new RequestAttemptStore(jdbc);
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('Site',7,'shared',2)");
        jdbc.update("""
                INSERT INTO ai_chat_message(id,session_id,role,content)
                VALUES(11,'Site','assistant','first'),(12,'Site','assistant','second')
                """);
        jdbc.update("INSERT INTO ai_chat_turn(id,session_id,user_id,status) VALUES('Turn','Site',8,'COMPLETED')");
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,assistant_message_id)
                VALUES('Run','Turn','Site',1,'SUSPENDED',11),('Resume','Turn','Site',2,'COMPLETED',12)
                """);
        invocation("first", "Run", 1, 1, 0, 8);
    }

    private void invocation(String id, String run, int attempt, int iteration, int retry, long actor) {
        String json = "{\"id\":\"" + id + "\"}";
        jdbc.update("""
                INSERT INTO ai_chat_actual_usage(invocation_id,session_id,provider,model,started_at,outcome)
                VALUES(?,'Site','provider','model',NOW(),'UNKNOWN')
                """, id);
        jdbc.update("""
                INSERT INTO ai_chat_request_evidence(invocation_id,session_id,actor_id,run_id,turn_id,
                    attempt_no,iteration_no,retry_no,snapshot_json,snapshot_sha256)
                VALUES(?,'Site',?,?,'Turn',?,?,?,?,?)
                """, id, actor, run, attempt, iteration, retry, json, RequestEvidence.digest(json));
    }

    private void snapshot(String run, String session, Long message) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished,assistant_message_id)
                VALUES(?,?,'WAITING_INPUT',1,0,'',FALSE,'[]',TRUE,?)
                """, run, session, message);
    }

    @Test void indexesOnlyTheBoundAttemptInIterationAndRetryOrderForTheExecutingUser() {
        invocation("later", "Resume", 2, 4, 0, 8);
        invocation("retry", "Resume", 2, 3, 1, 8);
        invocation("initial", "Resume", 2, 3, 0, 8);
        invocation("wrong-actor", "Resume", 2, 1, 0, 7);
        invocation("wrong-run", "Run", 2, 1, 0, 8);
        invocation("wrong-attempt", "Resume", 1, 1, 0, 8);
        invocation("wrong-usage", "Resume", 2, 2, 0, 8);
        jdbc.update("UPDATE ai_chat_actual_usage SET session_id='other' WHERE invocation_id='wrong-usage'");
        jdbc.update("UPDATE ai_chat_request_evidence SET response_received=TRUE WHERE invocation_id='retry'");
        jdbc.update("""
                UPDATE ai_chat_actual_usage SET outcome='REPORTED',input_tokens=5000000000,output_tokens=0
                WHERE invocation_id='retry'
                """);
        assertThat(store.read("Site", 8, 11, 0).orElseThrow()).isEqualTo(new RequestAttemptStore.Row(
                "Site", 11, "Run", "Turn", 1, 1, 0, "first", "provider", "model", false, "UNKNOWN",
                null, null, "{\"id\":\"first\"}", RequestEvidence.digest("{\"id\":\"first\"}"), 1, null));
        assertThat(store.read("Site", 8, 12, 0).orElseThrow().invocationId()).isEqualTo("initial");
        assertThat(store.read("Site", 8, 12, 1).orElseThrow()).isEqualTo(new RequestAttemptStore.Row(
                "Site", 12, "Resume", "Turn", 2, 3, 1, "retry", "provider", "model", true, "REPORTED",
                5_000_000_000L, 0L, "{\"id\":\"retry\"}", RequestEvidence.digest("{\"id\":\"retry\"}"), 3, null));
        assertThat(store.read("Site", 8, 12, 2).orElseThrow().invocationId()).isEqualTo("later");
        assertThat(store.read("Site", 8, 12, 3)).isEmpty();
        assertThat(store.read("Site", 8, 12, -1)).isEmpty();
        assertThat(store.read("Site", 7, 12, 0)).isEmpty();
    }

    @Test void requiresBothTheTurnAndTheEvidenceActorWithoutFallingBackToAnotherAnswer() {
        assertThat(store.read("Site", 8, 12, 0)).isEmpty();
        assertThat(store.read("Site", 8, 13, 0)).isEmpty();
        assertThat(store.read("Site", 7, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_turn SET user_id=7");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        assertThat(store.read("Site", 7, 11, 0)).isEmpty();
    }

    @Test void aSnapshotCanContradictButNeverReplaceTheUniqueAttempt() {
        snapshot("Run", "Site", 11L);
        assertThat(store.read("Site", 8, 11, 0)).isPresent();
        snapshot("unrelated", "Site", 11L);
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("DELETE FROM ai_chat_run_snapshot WHERE run_id='unrelated'");
        jdbc.update("UPDATE ai_chat_run_snapshot SET session_id='other'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_run_snapshot SET session_id='Site',assistant_message_id=NULL");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_run_snapshot SET assistant_message_id=12");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_run_snapshot SET assistant_message_id=11");
        jdbc.update("UPDATE ai_chat_run_attempt SET assistant_message_id=11,turn_id='missing' WHERE run_id='Resume'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("DELETE FROM ai_chat_run_attempt");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
    }

    @Test void onlyLocalEntriesInThePublishedRevisionAreAvailable() {
        var history = new AiMessageContextRepository(jdbc);
        var local = new AiMessageContextRepository.Entry("Site", 11);
        var state = new AiMessageContextRepository.State("Site", 0, null, "source", 10L, "THROUGH");
        history.initialize(state, List.of(local), 8, "FORK");
        assertThat(store.read("Site", 8, 11, 0)).isPresent();
        var reverted = history.advance(state, List.of(), 0L, 8, "REVERT");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        history.advance(reverted, List.of(new AiMessageContextRepository.Entry("source", 11)), null, 8, "RESTORE");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("DELETE FROM ai_chat_context_state WHERE session_id='Site'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('Fork',8,'branch',1)");
        history.initialize(new AiMessageContextRepository.State("Fork", 0, null, "Site", 11L, "THROUGH"),
                List.of(local), 8, "FORK");
        assertThat(store.read("Fork", 8, 11, 0)).isEmpty();
    }

    @Test void anInFlightProjectionCannotSurviveConcurrentRevertAndRestore() throws Exception {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        var history = new AiMessageContextRepository(jdbc);
        var local = List.of(new AiMessageContextRepository.Entry("Site", 11));
        var state = new AiMessageContextRepository.State("Site", 0, null, "source", 10L, "THROUGH");
        history.initialize(state, local, 8, "FORK");
        var selected = store.read("Site", 8, 11, 0).orElseThrow();
        var projected = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var reader = CompletableFuture.runAsync(() -> {
            projected.complete(null);
            resume.orTimeout(5, TimeUnit.SECONDS).join();
            tx.executeWithoutResult(status -> store.requireCurrent(selected, 8, 0));
        });
        projected.get(5, TimeUnit.SECONDS);
        tx.executeWithoutResult(status -> {
            var reverted = history.advance(state, List.of(), 0L, 8, "REVERT");
            history.advance(reverted, local, null, 8, "RESTORE");
        });
        resume.complete(null);
        assertThatThrownBy(() -> reader.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
        var refreshed = store.read("Site", 8, 11, 0).orElseThrow();
        tx.executeWithoutResult(status -> store.requireCurrent(refreshed, 8, 0));
    }

    @Test void rejectsChildrenDelegationsAndPrivateReceiptsEvenWithAnAnswerBinding() {
        jdbc.update("UPDATE ai_chat_session SET parent_session_id='parent' WHERE id='Site'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_session SET parent_session_id=NULL WHERE id='Site'");
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id)
                VALUES('Site','Run',8,'DELEGATION','DIRECT',9)
                """);
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("DELETE FROM ai_chat_input WHERE run_id='Run'");
        jdbc.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,source_ref,decision)
                VALUES('Site','Run',8,'DRAFT_RECEIPT','DECISION','draft','ACCEPTED')
                """);
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
    }

    @Test void collationAliasesCannotSupplyAnAnswerOrChangeTheStepCount() {
        for (String column : List.of("run_id", "turn_id", "session_id")) {
            jdbc.execute("ALTER TABLE ai_chat_run_attempt ALTER COLUMN " + column + " VARCHAR_IGNORECASE(64) NOT NULL");
        }
        jdbc.execute("ALTER TABLE ai_chat_message ALTER COLUMN role VARCHAR_IGNORECASE(16) NOT NULL");
        invocation("alias", "run", 1, 2, 0, 8);
        assertThat(store.read("Site", 8, 11, 0).orElseThrow().total()).isOne();
        assertThat(store.read("Site", 8, 11, 1)).isEmpty();
        assertThat(store.read("site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_message SET role='Assistant' WHERE id=11");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_message SET role='assistant' WHERE id=11");
        jdbc.update("UPDATE ai_chat_run_attempt SET session_id='site' WHERE run_id='Run'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        jdbc.update("UPDATE ai_chat_run_attempt SET session_id='Site',turn_id='turn' WHERE run_id='Run'");
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
    }

    @Test void duplicateInvocationPositionsHaveNoWinner() {
        invocation("duplicate", "Run", 1, 1, 0, 8);
        assertThat(store.read("Site", 8, 11, 0)).isEmpty();
        assertThat(store.read("Site", 8, 11, 1)).isEmpty();
    }
}
