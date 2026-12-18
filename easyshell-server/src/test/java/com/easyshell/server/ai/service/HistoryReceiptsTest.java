package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HistoryReceiptsTest {
    @Test
    void committedActionReplaysOnlyTheActorOwnedReceiptOnTheActiveBranch() {
        try (var f = new ChatWaitFixture("s", 1L)) {
            var jdbc = f.jdbc;
            var receipts = new HistoryReceipts(jdbc, new ObjectMapper(), new SensitiveDataFilter());
            var root = direct(jdbc);
            action(jdbc, "origin", "invoke1", "task_owned");
            assertThat(receipts.forHistory("s", 1L, List.of(root)).get(1L)).singleElement().satisfies(message ->
                    assertThat(message.getText()).contains("DISPATCHED", "task_owned", "invoke1").doesNotContain("private marker"));
            root.setId(2L);
            assertThat(receipts.forHistory("s", 1L, List.of(root))).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MAIN", "SUBAGENT"})
    void onlyACommittedSuccessorAndItsVerifiedInputCanSupplyAnEarlierAnswer(String loop) {
        try (var f = new ChatWaitFixture("s", 1L)) {
            var jdbc = f.jdbc;
            var receipts = new HistoryReceipts(jdbc, new ObjectMapper(), new SensitiveDataFilter());
            var root = direct(jdbc);
            decision(jdbc, loop, "ANSWERED");
            assertThat(receipts.forHistory("s", 1L, List.of(root))).isEmpty();
            successor(jdbc);
            assertThat(receipts.forHistory("s", 1L, List.of(root)).get(1L)).singleElement().satisfies(message ->
                    assertThat(message.getText()).contains("first-answer", "choice", "call-1").doesNotContain("omitted"));
            assertThat(receipts.forHistory("s", 2L, List.of(root))).isEmpty();
            jdbc.update("UPDATE ai_chat_question SET request_type='MCP_APPROVAL' WHERE id='q1'");
            assertThat(receipts.forHistory("s", 1L, List.of(root))).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CHAT", "REPORT"})
    void revertingASteerKeepsOnlyActionsBeforeItsDelivery(String kind) {
        try (var f = new ChatWaitFixture("s", 1L)) {
            var jdbc = f.jdbc;
            var receipts = new HistoryReceipts(jdbc, new ObjectMapper(), new SensitiveDataFilter());
            var root = direct(jdbc);
            action(jdbc, "origin", "before", "prior_task");
            var steer = message(jdbc, 2L, "REPORT".equals(kind) ? AiChatMessage.BACKGROUND : "user");
            jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id,queue_item_id)
                    VALUES ('s','origin',1,?,'STEER',2,12)
                    """, kind);
            action(jdbc, "origin", "middle", "middle_task");
            decision(jdbc, "MAIN", "ANSWERED");
            successor(jdbc);
            action(jdbc, "next", "after", "next_task");
            jdbc.update("""
                    UPDATE ai_chat_input SET created_at=CASE delivery
                        WHEN 'DIRECT' THEN '2026-01-01 00:00:00'
                        WHEN 'STEER' THEN '2026-01-01 00:00:02'
                        WHEN 'DECISION' THEN '2026-01-01 00:00:04' END
                    """);
            jdbc.update("""
                    UPDATE ai_chat_shell_invocation SET created_at=CASE invocation_id
                        WHEN 'before' THEN '2026-01-01 00:00:01'
                        WHEN 'middle' THEN '2026-01-01 00:00:03'
                        WHEN 'after' THEN '2026-01-01 00:00:04' END
                    """);

            var all = receipts.forHistory("s", 1L, List.of(root, steer));
            assertThat(all).containsOnlyKeys(1L, 2L);
            assertThat(all.get(1L)).singleElement().satisfies(m -> assertThat(m.getText()).contains("prior_task"));
            assertThat(all.get(2L)).satisfiesExactly(
                    m -> assertThat(m.getText()).contains("middle_task"),
                    m -> assertThat(m.getText()).contains("first-answer"),
                    m -> assertThat(m.getText()).contains("next_task"));
            assertThat(all.get(2L)).allSatisfy(m -> {
                assertThat(m.getMetadata()).containsEntry(ContinuationPayload.REFERENCE, ContinuationPayload.RECEIPT);
                assertThat(m.getText()).doesNotContain("private marker", "omitted", "prior_task", "masked-value", "masked-text");
            });

            var reverted = receipts.forHistory("s", 1L, List.of(root));
            assertThat(reverted).containsOnlyKeys(1L);
            assertThat(reverted.get(1L)).singleElement().satisfies(m -> assertThat(m.getText()).contains("prior_task"));
            var tail = receipts.forHistory("s", 1L, List.of(steer));
            assertThat(tail).containsOnlyKeys(2L);
            assertThat(tail.get(2L)).extracting(m -> m.getText())
                    .containsExactlyElementsOf(all.get(2L).stream().map(m -> m.getText()).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "SKIPPED"})
    void aQueuedReportCarriesTheExactDecisionWithoutAnyAnswerMaterial(String status) {
        try (var f = new ChatWaitFixture("s", 1L)) {
            var jdbc = f.jdbc;
            var receipts = new HistoryReceipts(jdbc, new ObjectMapper(), new SensitiveDataFilter());
            var report = message(jdbc, 1L, AiChatMessage.BACKGROUND);
            jdbc.update("""
                    INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,input_kind,delivery,message_id,queue_item_id)
                    VALUES ('s','origin',1,'REPORT','QUEUE',1,11)
                    """);
            decision(jdbc, "MAIN", status);
            successor(jdbc);
            assertThat(receipts.forHistory("s", 1L, List.of(report)).get(1L)).singleElement().satisfies(m ->
                    assertThat(m.getText()).contains(status, "askUser", "q1", "call-1")
                            .doesNotContain("\"text\"", "\"values\"", "Proceed?"));
            jdbc.update("UPDATE ai_chat_input SET decision='ANSWERED' WHERE continuation_id='c1'");
            assertThat(receipts.forHistory("s", 1L, List.of(report))).isEmpty();
        }
    }

    private static AiChatMessage direct(JdbcTemplate jdbc) {
        var root = message(jdbc, 1L, "user");
        ChatInputs.direct(jdbc, "s", 1L, "origin", root, new ChatInputs.Origin(ChatInputs.Kind.CHAT, 1L, null));
        return root;
    }

    private static AiChatMessage message(JdbcTemplate jdbc, long id, String role) {
        var row = new AiChatMessage();
        row.setSessionId("s");
        row.setId(id);
        row.setRole(role);
        jdbc.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(?,'s',?,'same')", id, role);
        return row;
    }

    private static void action(JdbcTemplate jdbc, String run, String invocation, String task) {
        jdbc.update("INSERT INTO task (id,name,status,timeout_seconds,created_by) VALUES (?,'fixture',2,600,1)", task);
        jdbc.update("""
                INSERT INTO ai_chat_shell_invocation(invocation_id,session_id,actor_user_id,origin_run_id,
                    tool_name,command_preview,dispatched_task_id)
                VALUES(?,'s',1,?,'executeScript','private marker',?)
                """, invocation, run, task);
    }

    private static void decision(JdbcTemplate jdbc, String loop, String status) {
        String answer = "ANSWERED".equals(status) ? """
                {"values":["choice","token=masked-value"],"text":"first-answer password=masked-text","private":"omitted"}
                """ : null;
        jdbc.update("UPDATE ai_chat_question SET state=?,resolved_by=1,resolved_at=NOW(),answer_json=? WHERE id='q1'",
                status, answer);
        jdbc.update("UPDATE ai_chat_continuation SET loop_kind=?,state='RESUMED',successor_run_id='next',payload_json=NULL WHERE id='c1'", loop);
        ChatInputs.decision(jdbc, "s", 1L, "origin", "c1", new ChatInputs.Origin(ChatInputs.Kind.ASK, 1L, "q1"), status);
    }

    private static void successor(JdbcTemplate jdbc) {
        jdbc.update("""
                INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status,started_at)
                SELECT 'next',turn_id,session_id,2,'RUNNING',NOW() FROM ai_chat_run_attempt WHERE run_id='origin'
                """);
    }
}
