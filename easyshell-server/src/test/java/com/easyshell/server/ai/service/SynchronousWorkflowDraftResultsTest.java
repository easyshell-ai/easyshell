package com.easyshell.server.ai.service;

import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Result;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.ResourceRef;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Status;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SynchronousWorkflowDraftResultsTest {
    @Test
    void collectsActualTrustedReturnWithServerInvocationIdsAndNoRetries() throws Exception {
        var application = mock(WorkflowDraftApplicationService.class);
        var context = new AiToolContext(1L, "ip", "session", new AiToolContext.Global());
        when(application.read(context, 123L, null)).thenReturn(
                new Result(Status.SUCCEEDED, "WORKFLOW_READ", new ResourceRef("workflow", "123", null),
                        new com.fasterxml.jackson.databind.ObjectMapper().readTree("{\"workflow\":{\"id\":123}}")));
        var collector = new SynchronousWorkflowDraftResults();
        var read = Arrays.stream(collector.wrap(new WorkflowDraftTool(application).callbacks(context)))
                .filter(callback -> callback.getToolDefinition().name().equals("readWorkflow")).findFirst().orElseThrow();
        assertThat(WorkflowDraftTool.isTrustedCallback(read)).isFalse();
        assertThat(collector.results()).isEmpty();
        read.call("{\"workflowId\":123}");
        read.call("{\"workflowId\":123}", new ToolContext(Map.of("callId", "untrusted-id")));
        assertThat(collector.results()).hasSize(2).allSatisfy(result -> {
            assertThat(result.getCallId()).startsWith("sync-").isNotEqualTo("untrusted-id");
            assertThat(result.getResult().resourceRef().id()).isEqualTo("123");
        });
        assertThat(collector.results()).extracting(result -> result.getCallId()).doesNotHaveDuplicates();
        verify(application, times(2)).read(context, 123L, null);
    }

    @Test
    void rejectsUntrustedCallbacksEvenWithWorkflowToolName() {
        var collector = new SynchronousWorkflowDraftResults();
        ToolCallback untrusted = mock(ToolCallback.class);
        assertThatThrownBy(() -> collector.wrap(new ToolCallback[]{untrusted}))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(untrusted);
        assertThat(collector.results()).isEmpty();
    }
}
