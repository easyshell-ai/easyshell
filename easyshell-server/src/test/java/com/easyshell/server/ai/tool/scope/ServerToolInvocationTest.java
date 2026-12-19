package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ServerToolInvocationTest {
    private final AiToolContext context = new AiToolContext(7L, "ip", "s", new AiToolContext.Global());

    @Test void onlyTheBoundProducerReportsAndNestedCallsCannotOverwriteIt() {
        assertThat(ServerToolInvocation.report(Status.SUCCEEDED, "SAVED")).isFalse();
        var captured = ServerToolInvocation.capture("outer", context, "notebook", () -> {
            var inner = ServerToolInvocation.capture("inner", context, "delegateTask", () -> {
                ServerToolInvocation.admitted();
                assertThat(ServerToolInvocation.report(Status.ACCEPTED, "CHILD_ADMITTED")).isTrue();
                throw new IllegalStateException("lost reply");
            });
            assertThat(inner.admitted()).isTrue();
            assertThat(inner.outcome()).isEqualTo(new ToolOutcome("inner", "delegateTask", Status.ACCEPTED, "CHILD_ADMITTED"));
            assertThat(inner.failure()).isInstanceOf(IllegalStateException.class);
            assertThat(ServerToolInvocation.currentId()).isEqualTo("outer");
            assertThat(ServerToolInvocation.report(Status.REJECTED, "MISSING_PLAN")).isTrue();
            assertThat(ServerToolInvocation.report(Status.SUCCEEDED, "SAVED")).isFalse();
            return "{\"status\":\"SUCCEEDED\"}";
        });
        assertThat(captured.admitted()).isFalse();
        assertThat(captured.failure()).isNull();
        assertThat(captured.outcome()).isEqualTo(new ToolOutcome("outer", "notebook", Status.REJECTED, "MISSING_PLAN"));
        assertThat(ServerToolInvocation.current()).isNull();
    }

    @Test void noReceiptFromUnboundCallsOrReturnedJsonAndUnsettledAdmissionsStayUnknown() {
        var unbound = ServerToolInvocation.capture("id", null, "notebook", () ->
                ServerToolInvocation.report(Status.SUCCEEDED, "SAVED"));
        assertThat(unbound.value()).isFalse();
        assertThat(unbound.outcome()).isNull();
        var opaque = ServerToolInvocation.capture("next", context, "notebook", () -> "{\"status\":\"SUCCEEDED\"}");
        assertThat(opaque.outcome()).isNull();
        var interrupted = ServerToolInvocation.capture("third", context, "notebook", () -> {
            ServerToolInvocation.admitted();
            assertThat(ServerToolInvocation.report(Status.SUCCEEDED, "private text")).isFalse();
            assertThat(ServerToolInvocation.report(Status.SUCCEEDED, "X".repeat(97))).isFalse();
            throw new IllegalStateException("lost acknowledgement");
        });
        assertThat(interrupted.admitted()).isTrue();
        assertThat(interrupted.outcome().status()).isEqualTo(Status.UNKNOWN);
        assertThat(interrupted.failure()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ServerToolInvocation.call("legacy", () -> { throw interrupted.failure(); }))
                .isSameAs(interrupted.failure());
        assertThat(ServerToolInvocation.current()).isNull();
    }
}
