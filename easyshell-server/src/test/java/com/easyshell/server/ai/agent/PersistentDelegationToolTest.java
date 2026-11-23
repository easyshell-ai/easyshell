package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PersistentDelegationToolTest {
    private final AgentDefinitionRepository repository = mock(AgentDefinitionRepository.class);
    private final BackgroundTaskManager background = mock(BackgroundTaskManager.class);
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);

    private DelegateTaskTool tool() {
        var agent = new AgentDefinition();
        agent.setName("expert");
        agent.setMode("subagent");
        when(repository.findByEnabledTrue()).thenReturn(List.of(agent));
        when(repository.findByNameAndEnabledTrue("expert")).thenReturn(Optional.of(agent));
        var tool = new DelegateTaskTool(repository, background, engine, mock(ChatModelFactory.class));
        var settings = mock(AgentDefinitionSettingsService.class);
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        tool.setAgentExecutionResolver(new AgentExecutionResolver(settings));
        tool.setDelegatedSessions(service);
        return tool;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bothModesUseSamePersistentServiceAndWaitForFinalChildResult(boolean async) {
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        when(service.delegate(eq(context), any(), eq("task"), eq("prompt"), eq(false), eq(true)))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "final answer"));
        assertThat(tool().forContext(context).delegateTask("expert", "task", "prompt", async))
                .contains("\"childSessionId\":\"child\"", "\"runId\":\"run\"", "\"status\":\"COMPLETED\"", "final answer");
        verify(service).delegate(eq(context), any(), eq("task"), eq("prompt"), eq(false), eq(true));
        verifyNoInteractions(background, engine);
    }

    @Test void waitingChildThrowsDelegationWaitExceptionWhenContinuationExists() {
        var tool = tool();
        var continuations = mock(com.easyshell.server.ai.service.AiChatContinuationService.class);
        tool.setContinuations(continuations);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        when(service.delegate(eq(context), any(), eq("task"), eq("prompt"), eq(false), eq(true)))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "WAITING_INPUT", ""));
        when(continuations.findActiveBySession("child")).thenReturn(new com.easyshell.server.ai.service.AiChatContinuationService.Row(
                "child-cont-1", "child", 7L, "run", "SUBAGENT", "RISK_CONFIRMATION", "task_1", "call-1", "executeScript",
                "WAITING", 1L, 1, "{}", "fp", null, null, java.time.LocalDateTime.now(), java.time.LocalDateTime.now().plusMinutes(10)));

        assertThatThrownBy(() -> tool.forContext(context).delegateTask("expert", "task", "prompt", false))
                .isInstanceOf(com.easyshell.server.ai.orchestrator.DelegationWaitException.class)
                .extracting("childSessionId", "childRunId", "childContinuationId")
                .containsExactly("child", "run", "child-cont-1");
    }

    @Test void userIdentityAloneCannotStartUnparentedPersistentDelegation() {
        assertThat(tool().forUser(7L, "ip").delegateTask("expert", "task", "prompt", true))
                .contains("父会话上下文");
        verifyNoInteractions(service, background, engine);
    }

    @Test void formalSlotCanBeDelegatedEvenWhenLegacyDefinitionWasPrimary() {
        var tool = tool();
        repository.findByNameAndEnabledTrue("expert").orElseThrow().setMode("primary");
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        when(service.delegate(eq(context), any(), eq("task"), eq("prompt"), eq(false), eq(true)))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "done"));
        assertThat(tool.forContext(context).delegateTask("expert", "task", "prompt", true)).contains("child");
        verifyNoInteractions(background, engine);
    }
}
