package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersistentTaskResultToolTest {
    private final BackgroundTaskManager background = mock(BackgroundTaskManager.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

    private GetTaskResultTool tool() {
        var tool = new GetTaskResultTool(background);
        tool.setDelegatedSessions(service);
        return tool;
    }

    @Test void usesPersistentRunAndTrustedParentWithoutLegacyFallback() {
        when(service.result(parent, "run")).thenReturn(
                new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "answer"));
        assertThat(tool().forContext(parent).getTaskResult("run"))
                .contains("\"childSessionId\":\"child\"", "\"runId\":\"run\"", "answer");
        verify(service).result(parent, "run");
        verifyNoInteractions(background);
    }

    @Test void userOnlyBindingFailsClosed() {
        assertThat(tool().forUser(7L, "ip").getTaskResult("run")).contains("父会话上下文");
        verifyNoInteractions(service, background);
    }

    @Test void failedLineageDoesNotFallBackOrLeakDiagnostics() {
        when(service.result(parent, "run")).thenThrow(new IllegalStateException("private diagnostic"));
        assertThat(tool().forContext(parent).getTaskResult("run"))
                .contains("无法读取").doesNotContain("private diagnostic");
        verifyNoInteractions(background);
    }

    @Test void schemaUsesActualMethodNameAndRunIdDescription() {
        var callbacks = ToolCallbacks.from(tool().forContext(parent));
        assertThat(callbacks).hasSize(1);
        assertThat(callbacks[0].getToolDefinition().name()).isEqualTo("getTaskResult");
        assertThat(callbacks[0].getToolDefinition().description()).contains("delegateTask", "runId")
                .doesNotContain("delegate_task");
    }
}
