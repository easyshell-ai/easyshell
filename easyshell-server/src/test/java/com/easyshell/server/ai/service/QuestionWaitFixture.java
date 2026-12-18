package com.easyshell.server.ai.service;

import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

final class QuestionWaitFixture {
    private QuestionWaitFixture() {}

    static ContinuationPayload ask(String id) {
        return payload(id, "askUser", "ip", null, null, "");
    }

    static void decide(JdbcTemplate jdbc, AiChatContinuationService service, String ref, String state) {
        var wait = service.findByWaitRef(ref);
        var result = JsonNodeFactory.instance.objectNode().put("status", state).put("questionId", ref);
        if ("ANSWERED".equals(state)) result.putObject("answer").put("text", "detail").putArray("values").add("a");
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,run_id,request_type,requested_by,question_text,schema_json,
                        state,expires_at,resolved_by,resolved_at,answer_json)
                VALUES(?,?,?,'ASK',?,'test','{"options":["a","b"],"allowSkip":true}',?,?,?,NOW(6),?)
                """, ref, wait.sessionId(), wait.suspendedRunId(), wait.userId(), state, wait.expiresAt(), wait.userId(),
                result.has("answer") ? result.get("answer").toString() : null);
        if (service.markReady(ref, "QUESTION", result.toString()) == null) throw new AssertionError("Missing wait");
        ChatInputs.decision(jdbc, wait.sessionId(), wait.userId(), wait.suspendedRunId(), wait.id(),
                new ChatInputs.Origin(ChatInputs.Kind.ASK, wait.userId(), ref), state);
    }

    static ContinuationPayload payload(String id, String name, String source, ContinuationPayload.TurnState state,
                                       ContinuationPayload.SubAgentSpec child, String partial) {
        var calls = List.of(new ContinuationPayload.ToolCallPayload(id, "function", name, "{}"));
        var assistant = new ContinuationPayload.MessagePayload("assistant", "", calls, List.of(), null);
        return new ContinuationPayload(ContinuationPayload.CURRENT_VERSION, source, "BUILD",
                child == null ? "expert" : child.name(), "provider", "model", true, "EXECUTE",
                new ContinuationPayload.ScopePayload("GLOBAL", null, List.of(), null, List.of()),
                List.of(assistant), calls, List.of(), id, List.of(),
                new ContinuationPayload.LoopPayload(1, 0, 1, partial),
                new ContinuationPayload.GuardPayload(Map.of(), List.of(), state), null, child, -1, null, null,
                "stream-" + id);
    }
}
