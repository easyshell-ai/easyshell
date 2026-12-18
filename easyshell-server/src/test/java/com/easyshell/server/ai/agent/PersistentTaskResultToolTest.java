package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersistentTaskResultToolTest {
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
    private final GetTaskResultTool tool = new GetTaskResultTool(service);

    @Test void usesPersistentRunAndTrustedParentWithoutLegacyFallback() {
        when(service.result(parent, "run")).thenReturn(
                new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "answer"));
        assertThat(tool.forContext(parent).getTaskResult("run"))
                .contains("\"childSessionId\":\"child\"", "\"runId\":\"run\"", "answer");
        verify(service).result(same(parent), eq("run"));
        verifyNoMoreInteractions(service);
    }

    @Test void missingParentOrRunFailsClosed() {
        assertThat(tool.getTaskResult("run")).isEqualTo("{\"status\":\"PARENT_REQUIRED\"}");
        assertThat(tool.forContext(parent).getTaskResult(null)).isEqualTo("{\"status\":\"RUN_ID_REQUIRED\"}");
        assertThat(tool.forContext(parent).getTaskResult(" ")).isEqualTo("{\"status\":\"RUN_ID_REQUIRED\"}");
        verifyNoInteractions(service);
    }

    @Test void failedLineageDoesNotFallBackOrLeakDiagnostics() {
        when(service.result(parent, "run")).thenThrow(new IllegalStateException("private diagnostic"));
        assertThat(tool.forContext(parent).getTaskResult("run"))
                .isEqualTo("{\"status\":\"RESULT_UNAVAILABLE\"}").doesNotContain("private diagnostic");
        verify(service).result(same(parent), eq("run"));
        verifyNoMoreInteractions(service);
    }

    @Test void schemaUsesActualMethodNameAndRunIdDescription() {
        var callbacks = ToolCallbacks.from(tool.forContext(parent));
        assertThat(callbacks).hasSize(1);
        assertThat(callbacks[0].getToolDefinition().name()).isEqualTo("getTaskResult");
        assertThat(callbacks[0].getToolDefinition().description()).contains("delegateTask", "runId")
                .doesNotContain("delegate_task");
        assertThat(callbacks[0].getToolDefinition().inputSchema())
                .contains("\"runId\"").doesNotContain("\"taskId\"", "\"userId\"", "\"sessionId\"");
    }
}
