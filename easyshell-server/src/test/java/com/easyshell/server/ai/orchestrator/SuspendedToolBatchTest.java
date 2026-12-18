package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.orchestrator.ContinuationPayload.MessagePayload;
import com.easyshell.server.ai.orchestrator.ContinuationPayload.ToolCallPayload;
import com.easyshell.server.ai.orchestrator.ContinuationPayload.ToolResponsePayload;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class SuspendedToolBatchTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiChatContinuationService service = new AiChatContinuationService(null, json,
            mock(PlatformTransactionManager.class));

    private static ToolCallPayload call(String id, String name) {
        return new ToolCallPayload(id, "function", name, "{}");
    }

    private ObjectNode batch(int version) {
        var calls = List.of(call("a", "read"), call("b", "read"), call("p", "askUser"),
                call("s", "askUser"), call("t", "read"));
        var done = List.of(new ToolResponsePayload("a", "read", "{}"), new ToolResponsePayload("b", "read", "{}"));
        var history = List.of(new MessagePayload("assistant", "", calls.subList(0, 2), List.of(), null),
                new MessagePayload("tool", null, List.of(), done, null),
                new MessagePayload("assistant", "ordinary reply", List.of(), List.of(), null),
                new MessagePayload("assistant", "", calls, List.of(), null));
        return json.valueToTree(new ContinuationPayload(version, "ip", "BUILD", "expert", "provider", "model",
                true, null, ContinuationPayload.scope(new AiToolContext.Global()), history, calls, done, "p",
                calls.subList(3, 5), new ContinuationPayload.LoopPayload(2, 0, 5, ""), null, null, null, -1,
                null, null, version == 1 ? null : "stream-p"));
    }

    private ContinuationPayload decode(int version, String body) {
        return service.payload(new AiChatContinuationService.Row("wait", "session", 1L, "run", "MAIN", "QUESTION",
                "ref", "p", "askUser", "RESUMING", 3, version, body, "fingerprint", "{}", null, null, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, ContinuationPayload.CURRENT_VERSION})
    void acceptsCompleteExchangesAndRejectsAmbiguityBeforeIndexingResults(int version) {
        var valid = batch(version);
        assertThat(decode(version, valid.toString()).remainingCalls()).extracting(ToolCallPayload::id)
                .containsExactly("s", "t");
        for (var fault : List.of("pending", "prior-id", "prior-name", "orphan", "incomplete", "predecessor-name",
                "predecessor-order", "missing", "pending-completed", "duplicate", "blank", "last", "remaining",
                "suffix-order", "suffix-arguments", "unrelated")) {
            var body = valid.deepCopy();
            var history = body.withArray("messages");
            var done = body.withArray("completedResponses");
            var siblings = body.withArray("remainingCalls");
            var calls = body.withArray("turnToolCalls");
            switch (fault) {
                case "pending" -> body.put("pendingToolCallId", "s");
                case "prior-id" -> ((ObjectNode) history.at("/1/toolResponses/1")).put("id", "a");
                case "prior-name" -> ((ObjectNode) history.at("/1/toolResponses/1")).put("name", "READ");
                case "orphan" -> history.remove(0);
                case "incomplete" -> history.remove(1);
                case "predecessor-name" -> ((ObjectNode) done.get(0)).put("name", "READ");
                case "predecessor-order" -> done.add(done.remove(0));
                case "missing" -> done.remove(1);
                case "pending-completed" -> done.addObject().put("id", "p").put("name", "askUser");
                case "duplicate", "blank" -> {
                    ((ObjectNode) calls.get(4)).put("id", "duplicate".equals(fault) ? "a" : " ");
                    ((ObjectNode) history.get(3)).set("toolCalls", calls.deepCopy());
                    siblings.set(1, calls.get(4));
                }
                case "last" -> ((ObjectNode) history.at("/3/toolCalls/2")).put("name", "other");
                case "remaining" -> siblings.remove(1);
                case "suffix-order" -> siblings.add(siblings.remove(0));
                case "suffix-arguments" -> ((ObjectNode) siblings.get(1)).put("arguments", "{\"x\":1}");
                case "unrelated" -> siblings.add(calls.get(0));
            }
            assertThatThrownBy(() -> decode(version, body.toString())).as(fault).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void currentWaitRequiresOneUnambiguousInvocation() {
        int version = ContinuationPayload.CURRENT_VERSION;
        var body = batch(version);
        var duplicate = "{\"pendingInvocationId\":\"other\"," + body.toString().substring(1);
        assertThatThrownBy(() -> decode(version, duplicate)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> decode(version, body + " {}")).isInstanceOf(IllegalStateException.class);
        body.remove("pendingInvocationId");
        assertThatThrownBy(() -> decode(version, body.toString())).isInstanceOf(IllegalStateException.class);
    }
}
