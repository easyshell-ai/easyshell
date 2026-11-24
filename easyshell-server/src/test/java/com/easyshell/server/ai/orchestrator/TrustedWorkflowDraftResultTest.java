package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class TrustedWorkflowDraftResultTest {
    private final WorkflowDraftTool factory = new WorkflowDraftTool(mock(WorkflowDraftApplicationService.class));
    private final AiToolContext context = new AiToolContext(7L, "127.0.0.1", "session", new AiToolContext.Global());

    private ToolCallback callback(String name) {
        return Arrays.stream(factory.callbacks(context)).filter(c -> c.getToolDefinition().name().equals(name))
                .findFirst().orElseThrow();
    }

    private String saved() {
        return """
                {"status":"SUCCEEDED","code":"WORKFLOW_DRAFT_CREATED",
                 "resourceRef":{"type":"workflow","id":"123","versionId":"456"},
                 "data":{"id":456,"draftId":456,"baseVersion":2,"definitionSha256":"%s",
                 "definition":{"huge":"%s"}}}
                """.formatted("a".repeat(64), "x".repeat(17_000));
    }

    @Test void onlyFactoryProvenanceCanProjectEvenWithIdenticalToolNameAndJson() {
        ToolCallback raw = Arrays.stream(ToolCallbacks.from(factory.forContext(context)))
                .filter(c -> c.getToolDefinition().name().equals("createWorkflowDraft")).findFirst().orElseThrow();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(raw, saved(), "call")).isNull();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(null, saved(), "call")).isNull();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback("createWorkflowDraft"), saved(), "call")).isNotNull();
    }

    @Test void projectsBeforeTruncationAndSerializesOnlyReviewedScalars() throws Exception {
        AgentEvent event = AgentEvent.toolResult(callback("createWorkflowDraft"), saved(), "exact-id", "assistant");
        assertThat(event.getToolResult()).contains("chars total").hasSizeLessThan(saved().length());
        var json = new ObjectMapper().valueToTree(event.getWorkflowDraftResult());
        assertThat(json.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(json.path("callId").textValue()).isEqualTo("exact-id");
        assertThat(json.path("result").path("draftId").longValue()).isEqualTo(456);
        assertThat(json.path("result").path("resourceRef").path("id").asText()).isEqualTo("123");
        assertThat(json.toString()).doesNotContain("huge", "definition\"", "invocationResult");
        assertThat(AgentEvent.toolResult("createWorkflowDraft", saved(), "assistant").getWorkflowDraftResult()).isNull();
    }

    @Test void invalidIdentityRevisionAndAmbiguousJsonFailClosed() {
        ToolCallback callback = callback("createWorkflowDraft");
        for (String invalid : List.of(saved().replace("\"SUCCEEDED\"", "\"success\""),
                saved().replace("\"id\":\"123\"", "\"id\":\"0123\""),
                saved().replace("\"draftId\":456", "\"draftId\":457"),
                saved().replace("\"id\":456", "\"id\":123"),
                saved().replace("\"baseVersion\":2", "\"baseVersion\":2.0"),
                saved().replace("a".repeat(64), "A".repeat(64)), saved() + " {}",
                saved().replace("\"status\":", "\"status\":\"FAILED\",\"status\":"))) {
            assertThat(TrustedWorkflowDraftResult.fromInvocation(callback, invalid, "call")).isNull();
        }
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback, saved(), " ")).isNull();
    }

    @Test void validationAndFailuresHaveNoResourceAndStoredResultsCannotReenterLiveRun() {
        var validation = TrustedWorkflowDraftResult.fromInvocation(callback("validateWorkflowDefinition"),
                "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_VALIDATED\",\"data\":{\"valid\":false}}", "validate");
        assertThat(validation.getResult().resourceRef()).isNull();
        assertThat(validation.getResult().validationValid()).isFalse();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback("saveWorkflowDraft"),
                "{\"status\":\"CONFLICT\",\"code\":\"WORKFLOW_VERSION_CONFLICT\"}", "conflict")
                .getResult().resourceRef()).isNull();
        var value = TrustedWorkflowDraftResult.fromInvocation(callback("createWorkflowDraft"), saved(), "call");
        String stored = TrustedWorkflowDraftResult.writeServerColumn(List.of(value));
        var restored = TrustedWorkflowDraftResult.readServerColumn(stored);
        assertThat(restored).hasSize(1);
        assertThat(restored.get(0).getResult()).isEqualTo(value.getResult());
        assertThat(new OrchestrationRun().recordTrustedToolResult(restored.get(0))).isFalse();
        assertThatThrownBy(() -> TrustedWorkflowDraftResult.writeServerColumn(restored)).isInstanceOf(IllegalArgumentException.class);
        assertThat(TrustedWorkflowDraftResult.readServerColumn("[{\"schemaVersion\":2}]")).isEmpty();
    }

    @Test void validationRequiresStrictBooleanAndPersistsOnlyItsScalarOutcome() throws Exception {
        ToolCallback callback = callback("validateWorkflowDefinition");
        for (boolean valid : List.of(true, false)) {
            var projected = TrustedWorkflowDraftResult.fromInvocation(callback,
                    "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_VALIDATED\",\"data\":{\"valid\":"
                            + valid + ",\"issues\":[\"private detail\"]}}", "validation");
            assertThat(projected.getResult().validationValid()).isEqualTo(valid);
            assertThat(projected.getResult().resourceRef()).isNull();
            String column = TrustedWorkflowDraftResult.writeServerColumn(List.of(projected));
            assertThat(column).doesNotContain("issues", "private detail", "\"data\"");
            assertThat(TrustedWorkflowDraftResult.readServerColumn(column).get(0).getResult().validationValid())
                    .isEqualTo(valid);
        }
        for (String data : List.of("{}", "{\"valid\":null}", "{\"valid\":\"true\"}", "{\"valid\":1}")) {
            assertThat(TrustedWorkflowDraftResult.fromInvocation(callback,
                    "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_VALIDATED\",\"data\":" + data + "}",
                    "validation")).isNull();
        }
        var read = TrustedWorkflowDraftResult.fromInvocation(callback("readWorkflow"),
                "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_READ\","
                        + "\"resourceRef\":{\"type\":\"workflow\",\"id\":\"12\"},\"data\":{\"workflow\":{\"id\":12},\"valid\":true}}", "read");
        assertThat(read.getResult().validationValid()).isNull();
        var failed = TrustedWorkflowDraftResult.fromInvocation(callback,
                "{\"status\":\"INVALID\",\"code\":\"WORKFLOW_PARAM_INVALID\",\"data\":{\"valid\":true}}", "failed");
        assertThat(failed.getResult().validationValid()).isNull();
    }

    @Test void readsCheckVersionIdentityOrWrappedWorkflowIdentityWithoutConfusingThem() {
        ToolCallback callback = callback("readWorkflow");
        String version = "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_READ\","
                + "\"resourceRef\":{\"type\":\"workflow\",\"id\":\"123\",\"versionId\":\"456\"},"
                + "\"data\":{\"id\":456}}";
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback, version, "version")).isNotNull();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback,
                version.replace("\"id\":456", "\"id\":123"), "wrong-version")).isNull();
        String detail = "{\"status\":\"SUCCEEDED\",\"code\":\"WORKFLOW_READ\","
                + "\"resourceRef\":{\"type\":\"workflow\",\"id\":\"123\"},"
                + "\"data\":{\"workflow\":{\"id\":123},\"draft\":{\"id\":456}}}";
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback, detail, "detail")).isNotNull();
        assertThat(TrustedWorkflowDraftResult.fromInvocation(callback,
                detail.replace("\"id\":123", "\"id\":456"), "wrong-workflow")).isNull();
    }

    @Test void collectorIsBoundedDeduplicatedImmutableAndFrozenAtQuiescence() {
        var run = new OrchestrationRun();
        ToolCallback callback = callback("createWorkflowDraft");
        var first = TrustedWorkflowDraftResult.fromInvocation(callback, saved(), "call-0");
        assertThat(run.recordTrustedToolResult(first)).isTrue();
        assertThat(run.recordTrustedToolResult(first)).isFalse();
        var snapshot = run.trustedToolResults();
        for (int i = 1; i < 128; i++) assertThat(run.recordTrustedToolResult(
                TrustedWorkflowDraftResult.fromInvocation(callback, saved(), "call-" + i))).isTrue();
        assertThat(snapshot).hasSize(1);
        assertThatThrownBy(() -> snapshot.clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(run.recordTrustedToolResult(TrustedWorkflowDraftResult.fromInvocation(callback, saved(), "overflow"))).isFalse();
        run.finishScheduling();
        assertThat(run.quiescence()).isCompleted();
        assertThat(run.trustedToolResults()).hasSize(128);
    }

    @Test void admittedCallCanRecordCommittedResultAfterCancellationBeforeQuiescence() {
        var run = new OrchestrationRun();
        run.call(() -> {
            run.cancel();
            assertThat(run.recordTrustedToolResult(TrustedWorkflowDraftResult.fromInvocation(
                    callback("createWorkflowDraft"), saved(), "late"))).isTrue();
            return null;
        });
        run.finishScheduling();
        assertThat(run.recordTrustedToolResult(TrustedWorkflowDraftResult.fromInvocation(
                callback("createWorkflowDraft"), saved(), "too-late"))).isFalse();
        assertThat(run.trustedToolResults()).hasSize(1);
    }
}
