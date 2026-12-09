package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatQuestionServiceTest {
    private JdbcTemplate jdbc;
    private AiChatQuestionService service;
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AiChatSession session = new AiChatSession();
    private AiChatContinuationService continuations;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:questions-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY, parent_session_id varchar)");
        jdbc.execute("CREATE TABLE ai_chat_run_snapshot(session_id varchar, run_id varchar, finished boolean, created_at timestamp)");
        db.support.ChatQuestionSchema.DDL.forEach(jdbc::execute);
        jdbc.execute("ALTER TABLE ai_chat_question ADD COLUMN requested_by BIGINT NULL");
        db.support.ChatContinuationSchema.DDL.forEach(jdbc::execute);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/migration/V1_2_96__chat_continuation_successor.sql"))
                .execute(source);
        jdbc.execute("ALTER TABLE ai_chat_continuation ADD parent_link_required BOOLEAN NOT NULL DEFAULT FALSE");
        var user = new User(); user.setId(1L); user.setUsername("operator"); user.setStatus(1);
        when(users.requireActive(1L)).thenReturn(user);
        when(access.requireReadable(anyString(), eq(1L))).thenReturn(session);
        var transactions = new DataSourceTransactionManager(source);
        service = new AiChatQuestionService(jdbc, new ObjectMapper(), users, access, audit,
                new SensitiveDataFilter(), transactions);
        continuations = new AiChatContinuationService(jdbc, new ObjectMapper(), transactions);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "continuations", continuations);
    }

    @Test void questionCreationTimestampUsesTheJvmClockForTimelineOrdering() {
        service.ask(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()),
                "Which host?", List.of("a", "b"), false, true, false, 30);
        var createdAt = jdbc.query("SELECT created_at FROM ai_chat_question WHERE session_id='chat_1'",
                rs -> rs.next() ? rs.getTimestamp(1).toLocalDateTime() : null);
        assertThat(createdAt).isNotNull();
        assertThat(java.time.Duration.between(createdAt, java.time.LocalDateTime.now()).abs())
                .isLessThan(java.time.Duration.ofMinutes(2));
    }

    @Test void questionIsDurableAndTheAnswerIsAtomic() {
        var context = new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global());
        String waiting = service.ask(context, "Which host?", List.of("a", "b"), false, true, true, 30);
        assertThat(waiting).contains("\"status\":\"WAITING_INPUT\"");
        String id = jdbc.query("SELECT id FROM ai_chat_question WHERE state='PENDING'",
                rs -> rs.next() ? rs.getString(1) : null);
        assertThat(id).isNotNull();

        var answer = service.answer(id, new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("b"), "because it is the target", 1), 1L, "ip");
        var view = answer.question();
        assertThat(view.state()).isEqualTo("ANSWERED");
        assertThat(answer.suspended()).isFalse();
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id=?", String.class, id))
                .isEqualTo("ANSWERED");
        assertThat(service.history("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .contains(id);
        assertThat(service.history("chat_1", 1L, true).get(0).answerValues()).containsExactly("b");
    }

    @Test void answerRejectsWrongVersionAndInvalidOptionWithoutChangingTheRow() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\",\"b\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":true}");
        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("c"), null, 1), 1L, "ip")).hasMessage("QUESTION_OPTION_INVALID");
        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 2), 1L, "ip")).hasMessage("QUESTION_VERSION_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void listIsScopedToTheSessionTreeAndSkipsExpiredRows() {
        jdbc.update("INSERT INTO ai_chat_session(id,parent_session_id) VALUES('chat_1',NULL),('child','chat_1'),('other',NULL)");
        insert("q1", "chat_1", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        insert("q2", "child", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        insert("q3", "other", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        when(access.requireReadable("chat_1", 1L)).thenReturn(session);
        assertThat(service.list("chat_1", 1L, true)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly("q1", "q2");
        assertThat(service.list("chat_1", 1L, false)).extracting(AiChatQuestionService.QuestionView::id)
                .containsExactly("q1");
    }

    @Test void answerIsRejectedWhenItsRunIsNoLongerActive() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        jdbc.update("UPDATE ai_chat_question SET run_id='run-ended' WHERE id='q1'");
        var runs = mock(AiChatRuns.class);
        when(runs.isActive("run-ended")).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runs", runs);

        assertThatThrownBy(() -> service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 1), 1L, "ip")).hasMessage("QUESTION_RUN_ENDED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void suspendModeCreatesTheQuestionWithoutHoldingAThread() {

        String result = service.ask(new AiToolContext(1L, "ip", "chat_1", new AiToolContext.Global()),
                "Which host?", List.of("a", "b"), false, true, false, null);

        assertThat(result).contains("\"status\":\"WAITING_INPUT\"");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE session_id='chat_1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void answerResumesAWaitingContinuationEvenThoughTheOldRunEnded() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[\"a\"],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        jdbc.update("UPDATE ai_chat_question SET run_id='run-ended' WHERE id='q1'");
        var runs = mock(AiChatRuns.class);
        when(runs.isActive("run-ended")).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "runs", runs);
        String continuationId = continuations.createWaiting("chat_1", 1L, "run-ended", "MAIN", "QUESTION",
                "q1", "call-1", "askUser", payload(), "fingerprint",
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(10));
        var resumer = mock(ContinuationResumer.class);
        when(resumer.tryResume(continuationId)).thenReturn("run-2");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "continuationResumer", resumer);

        var answer = service.answer("q1", new AiChatQuestionService.AnswerRequest(
                "ANSWER", List.of("a"), null, 1), 1L, "ip");

        assertThat(answer.question().state()).isEqualTo("ANSWERED");
        assertThat(answer.resumedRunId()).isEqualTo("run-2");
        assertThat(answer.suspended()).isTrue();
        assertThat(continuations.find(continuationId).state()).isEqualTo("READY");
        assertThat(continuations.find(continuationId).answerJson()).contains("\"status\":\"ANSWERED\"");
        verify(resumer).tryResume(continuationId);
    }

    @Test void startupKeepsQuestionsOwnedByAnActiveContinuation() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        continuations.createWaiting("chat_1", 1L, "run-1", "MAIN", "QUESTION", "q1", "call-1",
                "askUser", payload(), "fingerprint",
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(10));

        service.cancelOrphanedPending();

        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("PENDING");
    }

    @Test void startupCancelsEveryOrphanedPendingQuestion() {
        insert("q1", "chat_1", "PENDING", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");
        insert("q2", "chat_1", "ANSWERED", "{\"options\":[],\"multiple\":false,\"allowText\":true,\"allowSkip\":false}");

        service.cancelOrphanedPending();

        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q1'", String.class))
                .isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_question WHERE id='q2'", String.class))
                .isEqualTo("ANSWERED");
    }

    private com.easyshell.server.ai.orchestrator.ContinuationPayload payload() {
        return new com.easyshell.server.ai.orchestrator.ContinuationPayload(
                com.easyshell.server.ai.orchestrator.ContinuationPayload.CURRENT_VERSION, "ip", "BUILD",
                "expert", "provider", "model", true, "EXECUTE",
                new com.easyshell.server.ai.orchestrator.ContinuationPayload.ScopePayload(
                        "GLOBAL", null, List.of(), null, List.of()),
                List.of(), List.of(), List.of(), "call-1", List.of(),
                new com.easyshell.server.ai.orchestrator.ContinuationPayload.LoopPayload(1, 0, 1, ""),
                new com.easyshell.server.ai.orchestrator.ContinuationPayload.GuardPayload(
                        java.util.Map.of(), List.of()), null, null, -1, null, null);
    }

    private void insert(String id, String sessionId, String state, String schema) {
        jdbc.update("INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,"
                        + "request_version,expires_at) VALUES(?,?,?,?,?,?,1,DATEADD('SECOND',300,CURRENT_TIMESTAMP))",
                id, sessionId, "ASK", "question " + id, schema, state);
    }
}
