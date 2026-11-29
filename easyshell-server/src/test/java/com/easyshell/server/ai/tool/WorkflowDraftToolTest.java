package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Result;
import com.easyshell.server.workflow.service.WorkflowDraftApplicationService.Status;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class WorkflowDraftToolTest {
    private final WorkflowDraftApplicationService application = mock(WorkflowDraftApplicationService.class);
    private final AiToolContext context = new AiToolContext(7L, "127.0.0.1", "real-session",
            new AiToolContext.Global());
    private final WorkflowDraftTool factory = new WorkflowDraftTool(application);

    @Test
    void unboundBeanHasNoToolsAndBoundCallbacksHaveExactlyFourDraftCapabilities() {
        assertThat(Arrays.stream(WorkflowDraftTool.class.getMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class))).isEmpty();
        assertThat(Arrays.stream(factory.callbacks(context)).map(callback -> callback.getToolDefinition().name()))
                .containsExactlyInAnyOrder("createWorkflowDraft", "readWorkflow",
                        "validateWorkflowDefinition", "saveWorkflowDraft");
        assertThat(Arrays.stream(WorkflowDraftTool.Bound.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class))
                .flatMap(method -> Arrays.stream(method.getParameterTypes())))
                .doesNotContain(AiToolContext.class, org.springframework.security.core.Authentication.class);
    }

    @Test
    void passesOnlyCapturedContextAndDoesNotRetryFailuresOrExposeDiagnostics() {
        var bound = factory.forContext(context);
        when(application.create(context, null, null, null))
                .thenThrow(new IllegalStateException("sensitive provider diagnostic"));
        Result result = bound.createWorkflowDraft(null, null, null);
        assertThat(result.status()).isEqualTo(Status.FAILED);
        assertThat(result.resourceRef()).isNull();
        assertThat(result.toString()).doesNotContain("sensitive provider diagnostic");
        verify(application, times(1)).create(context, null, null, null);
    }

    @Test
    void refusesAmbientTransactionBeforeInvokingMutation() {
        var bound = factory.forContext(context);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThat(bound.createWorkflowDraft(null, null, null).status()).isEqualTo(Status.FAILED);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        verify(application, never()).create(any(), any(), any(), any());
    }

    @Test
    void contextAdmissionFailureDoesNotCreateBoundTool() {
        doThrow(new BusinessException(403, "denied")).when(application).requireGlobalContext(context);
        assertThatThrownBy(() -> factory.forContext(context)).isInstanceOf(BusinessException.class);
    }

    @Test
    void onlyFactoryCallbacksCarryProvenanceAndBothCallSignaturesDelegateActualResult() {
        var callbacks = factory.callbacks(context);
        assertThat(callbacks).allSatisfy(callback -> {
            assertThat(callback).isInstanceOf(WorkflowDraftTool.TrustedCallback.class);
            assertThat(WorkflowDraftTool.isTrustedCallback(callback)).isTrue();
            assertThat(callback.getToolMetadata()).isNotNull();
        });
        assertThat(ToolCallbacks.from(factory.forContext(context)))
                .allSatisfy(callback -> assertThat(WorkflowDraftTool.isTrustedCallback(callback)).isFalse());
        assertThat(WorkflowDraftTool.isTrustedCallback(mock(ToolCallback.class))).isFalse();
        assertThat(WorkflowDraftTool.isTrustedCallback(null)).isFalse();
        assertThat(Arrays.stream(WorkflowDraftTool.TrustedCallback.class.getDeclaredConstructors()))
                .allSatisfy(constructor -> assertThat(java.lang.reflect.Modifier.isPrivate(constructor.getModifiers()))
                        .isTrue());

        when(application.read(context, 1L, null)).thenReturn(new Result(Status.NOT_FOUND,
                "WORKFLOW_RESOURCE_NOT_FOUND", null, null));
        ToolCallback read = Arrays.stream(callbacks)
                .filter(callback -> callback.getToolDefinition().name().equals("readWorkflow"))
                .findFirst().orElseThrow();
        assertThat(read.call("{\"workflowId\":1}" )).contains("NOT_FOUND");
        assertThat(read.call("{\"workflowId\":1}", new ToolContext(java.util.Map.of())))
                .contains("NOT_FOUND");
        verify(application, times(2)).read(context, 1L, null);
    }
}
