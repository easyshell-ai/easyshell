package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.model.dto.ScriptRequest;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.service.ScriptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B1-a regression: ScriptManageTool used to save scripts with a hardcoded userId of 1L.
 * Use the actual session user and refuse creation if the context is missing.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ScriptManageTool — 用户上下文")
class ScriptManageToolTest {

    @Mock
    private ScriptService scriptService;

    @Mock
    private com.easyshell.server.security.ScriptAccess access;

    private ScriptManageTool tool;

    @BeforeEach
    void setUp() {
        tool = new ScriptManageTool(scriptService, access);
    }

    @Test
    @DisplayName("createScript 使用上下文中的真实 userId，而不是硬编码 1L")
    void createScript_usesRealUserIdFromContext() {
        Script saved = new Script();
        saved.setId(7L);
        saved.setName("disk");
        when(scriptService.create(any(ScriptRequest.class), eq(42L))).thenReturn(saved);

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.createScript("disk", "df -h", "check disk");

        assertThat(result).contains("7");
        verify(scriptService).create(any(ScriptRequest.class), eq(42L));
        verify(scriptService, never()).create(any(ScriptRequest.class), eq(1L));
    }

    @Test
    @DisplayName("没有用户上下文时拒绝创建脚本（fail-closed）")
    void createScript_withoutContext_isRefused() {
        String result = tool.createScript("disk", "df -h", "check disk");

        assertThat(result).contains("拒绝");
        verifyNoInteractions(scriptService);
    }

    @Test void disablingActorAfterBindingPreventsScriptWrite() {
        var bound=tool.forUser(42L,"");
        org.mockito.Mockito.doThrow(new com.easyshell.server.common.exception.BusinessException(401,"disabled"))
                .when(access).requireActiveUser(42L);
        assertThat(bound.createScript("name","echo safe","description")).isEqualTo("SCRIPT_CREATION_DENIED");
        verifyNoInteractions(scriptService);
    }

    @ParameterizedTest
    @CsvSource({"created, SUCCEEDED", "wrongActor, UNKNOWN", "lostAck, UNKNOWN", "revoked, REJECTED"})
    void theReviewedSaveRequiresAnExactOwnerAndNeverLeaksDiagnostics(String scenario, ToolOutcome.Status expected) {
        var decisions = new PlatformOperationConfirmationManager();
        ReflectionTestUtils.setField(tool, "gate", new PlatformOperationGate(decisions));
        var bound = tool.forUser(42L, "ip");
        var run = new OrchestrationRun();
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> {
            assertThat(decisions.decide((String) event.getPlatformOperationData().get("operationId"),
                    "session", 42L, true, "ip")).isTrue();
            if (scenario.equals("revoked")) org.mockito.Mockito.doThrow(new IllegalStateException("private"))
                    .when(access).requireActiveUser(42L);
        });
        if (!scenario.equals("revoked")) {
            when(scriptService.create(any(), eq(42L))).thenAnswer(call -> {
                if (scenario.equals("lostAck")) throw new IllegalStateException("private SUCCEEDED");
                var script = new Script();
                script.setId(9L);
                script.setCreatedBy(scenario.equals("wrongActor") ? 1L : 42L);
                script.setName("SUCCEEDED");
                script.setContent("fixture");
                return script;
            });
        }
        var context = new AiToolContext(42L, "ip", "session", new AiToolContext.Global());
        var result = run.call(() -> ServerToolInvocation.capture(run.newToolInvocationId(), context,
                "requestCreateScript", () -> bound.requestCreateScript("SUCCEEDED", "fixture", null)));
        assertThat(result.failure()).isNull();
        assertThat(result.value()).doesNotContain("private");
        assertThat(result.outcome().status()).isEqualTo(expected);
        if (scenario.equals("revoked")) verifyNoInteractions(scriptService);
        else verify(scriptService).create(any(), eq(42L));
    }
}
