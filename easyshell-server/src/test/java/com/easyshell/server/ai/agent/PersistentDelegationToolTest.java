package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PersistentDelegationToolTest {
    private final AgentDefinitionSettingsService settings = mock(AgentDefinitionSettingsService.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final DelegateTaskTool tool = new DelegateTaskTool(new AgentExecutionResolver(settings), service);
    private final AiToolContext context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

    @Test void delegatesFormalSlotAsAChildAndReturnsOnlyTheReceipt() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt")))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "RUNNING", ""));
        assertThat(tool.forContext(context).delegateTask("expert", "task", "prompt"))
                .contains("\"childSessionId\":\"child\"", "\"runId\":\"run\"", "\"status\":\"RUNNING\"", "background-result")
                .doesNotContain("\"content\"");
        verify(service).delegate(same(context), argThat(agent -> "expert".equals(agent.getName())
                && "subagent".equals(agent.getMode())), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }

    @Test void missingParentContextCannotStartDelegation() {
        assertThat(tool.delegateTask("expert", "task", "prompt"))
                .contains("\"status\":\"PARENT_REQUIRED\"", "\"executed\":false");
        assertThat(tool.forContext(context).delegateTask("expert", "task", " "))
                .contains("\"status\":\"PROMPT_REQUIRED\"", "\"executed\":false");
        verifyNoInteractions(service, settings);
    }

    @Test void springCallbackReportsOnlyAdmissionUnderItsServerIdentity() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt")))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "RUNNING", "private answer"));
        var callback = ToolCallbacks.from(tool.forContext(context))[0];
        var call = ServerToolInvocation.capture("server-1", context, callback.getToolDefinition().name(), () ->
                callback.call("""
                        {"agentType":"expert","description":"task","prompt":"prompt"}
                        """));
        assertThat(call.failure()).isNull();
        assertThat(call.admitted()).isTrue();
        assertThat(call.outcome()).isEqualTo(new ToolOutcome("server-1", "delegateTask",
                ToolOutcome.Status.ACCEPTED, "DELEGATION_ADMITTED"));
        assertThat(call.value()).contains("child", "run", "RUNNING").doesNotContain("private answer", "COMPLETED");
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }

    @Test void wrongInvocationCannotSubmitOrAttachAReceiptToAnotherCall() {
        var other = new AiToolContext(8L, "ip", "parent", context.scope());
        var bound = tool.forContext(context);
        var wrongActor = ServerToolInvocation.capture("a", other, "delegateTask", () ->
                bound.delegateTask("expert", "task", "prompt"));
        var wrongTool = ServerToolInvocation.capture("b", context, "notebook", () ->
                bound.delegateTask("expert", "task", "prompt"));
        var unbound = ServerToolInvocation.capture("c", null, "delegateTask", () ->
                bound.delegateTask("expert", "task", "prompt"));
        for (var call : java.util.List.of(wrongActor, wrongTool, unbound)) {
            assertThat(call.value()).contains("INVOCATION_MISMATCH");
            assertThat(call.admitted()).isFalse();
            assertThat(call.outcome()).isNull();
        }
        verifyNoInteractions(settings, service);
    }

    @Test void resolverRefusalAndFailureAreKnownBeforeSubmission() {
        var bound = tool.forContext(context);
        var invalid = ServerToolInvocation.capture("a", context, "delegateTask", () ->
                bound.delegateTask("unknown", "task", "prompt"));
        assertThat(invalid.admitted()).isFalse();
        assertThat(invalid.outcome()).isEqualTo(new ToolOutcome("a", "delegateTask",
                ToolOutcome.Status.REJECTED, "INVALID_AGENT_SLOT"));
        when(settings.resolve("expert")).thenThrow(new IllegalStateException("private"));
        var failed = ServerToolInvocation.capture("b", context, "delegateTask", () ->
                bound.delegateTask("expert", "task", "prompt"));
        assertThat(failed.admitted()).isFalse();
        assertThat(failed.outcome()).isEqualTo(new ToolOutcome("b", "delegateTask",
                ToolOutcome.Status.FAILED, "AGENT_SLOT_UNAVAILABLE"));
        verifyNoInteractions(service);
    }

    @Test void aDifferentFollowUpChildIsNotAnAdmissionReceipt() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt"), eq("child"), anyList(), anyList()))
                .thenReturn(new AiDelegatedSessionService.Result("CHILD", "wrong-run", "RUNNING", ""));
        var call = ServerToolInvocation.capture("a", context, "delegateTask", () ->
                tool.forContext(context).delegateTask("expert", "task", "prompt", "child", null, null));
        assertThat(call.outcome().status()).isEqualTo(ToolOutcome.Status.UNKNOWN);
        assertThat(call.value()).contains("OUTCOME_UNKNOWN").doesNotContain("CHILD", "wrong-run");
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"), eq("child"), anyList(), anyList());
        verifyNoMoreInteractions(service);
    }

    @Test void schemaOnlyAcceptsTheDelegationInputs() {
        var callbacks = ToolCallbacks.from(tool.forContext(context));
        assertThat(callbacks).hasSize(1);
        assertThat(callbacks[0].getToolDefinition().inputSchema())
                .contains("\"agentType\"", "\"description\"", "\"prompt\"")
                .doesNotContain("\"async\"", "\"userId\"", "\"sessionId\"", "\"sourceIp\"");
    }

    @Test void admissionFailureDoesNotLeakDiagnosticsOrRetry() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        when(service.delegate(same(context), any(), eq("task"), eq("prompt")))
                .thenThrow(new IllegalStateException("private diagnostic"));
        assertThat(tool.forContext(context).delegateTask("expert", "task", "prompt"))
                .contains("\"status\":\"OUTCOME_UNKNOWN\"", "\"retryable\":false")
                .doesNotContain("private diagnostic", "RUNNING", "\"executed\":false");
        verify(service).delegate(same(context), any(), eq("task"), eq("prompt"));
        verifyNoMoreInteractions(service);
    }
}
