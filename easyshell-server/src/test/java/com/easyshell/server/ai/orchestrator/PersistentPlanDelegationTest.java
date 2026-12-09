package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PersistentPlanDelegationTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void planUsesExactParentContextAndPersistentService(boolean selected) throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        var service = mock(AiDelegatedSessionService.class);
        engine.setDelegatedSessions(service);
        var scope = selected
                ? new ResourceScope("resource", ResourceType.CLUSTER, "41", 0, 7L, "ip",
                    List.of(new ResourceScope.HostTarget("host", 1)), 3L)
                : new ResourceScope("resource", ResourceType.HOST, "host", 1, 7L, "ip",
                    List.of(new ResourceScope.HostTarget("host", 1)));
        AiToolContext.Scope inherited = selected ? new AiToolContext.Selected(
                com.easyshell.server.ai.tool.scope.ResourceSelection.select(scope, List.of("host")))
                : new AiToolContext.Resource(scope);
        var context = new AiToolContext(7L, "ip", "parent", inherited);
        var request = new OrchestratorRequest();
        request.setSessionId("parent");
        request.setUserId(7L);
        request.setSourceIp("ip");
        request.setToolContext(context);
        var agent = new AgentDefinition();
        when(service.delegate(context, agent, "step", "prompt", false, true)).thenReturn(
                new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "answer"));
        assertThat(engine.delegateSubAgent(agent, "prompt", "step", request)).isEqualTo("answer");
        verify(service).delegate(same(context), same(agent), eq("step"), eq("prompt"), eq(false), eq(true));
        request.setToolContext(null);
        assertThatThrownBy(() -> engine.delegateSubAgent(agent, "prompt", "step", request))
                .hasMessageContaining("Trusted parent");
        assertThatThrownBy(() -> engine.executeAsSubAgent(agent, "prompt", null, 7L, "ip"))
                .hasMessageContaining("Trusted parent");
        verifyNoMoreInteractions(service);
    }

    @Test
    void waitingDelegatedChildRaisesTheSuspensionSignal() throws Exception {
        var constructor = OrchestratorEngine.class.getDeclaredConstructors()[0];
        var engine = (OrchestratorEngine) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> mock(type)).toArray());
        var service = mock(AiDelegatedSessionService.class);
        var continuations = mock(com.easyshell.server.ai.service.AiChatContinuationService.class);
        engine.setDelegatedSessions(service);
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "continuations", continuations);
        var context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
        var request = new OrchestratorRequest();
        request.setSessionId("parent"); request.setUserId(7L); request.setSourceIp("ip");
        request.setToolContext(context);
        var agent = new AgentDefinition();
        when(service.delegate(context, agent, "step", "prompt", false, true, true)).thenReturn(
                new AiDelegatedSessionService.Result("child", "run-child", "WAITING_INPUT", ""));
        when(continuations.findChildSuspension("child", "run-child")).thenReturn(new com.easyshell.server.ai.service.AiChatContinuationService.Row(
                "child-c1", "child", 7L, "run-child", "SUBAGENT", "QUESTION", "q1", "call-1",
                "askUser", "WAITING", 1L, 1, "{}", "fp", null, null,
                java.time.LocalDateTime.now(), java.time.LocalDateTime.now().plusMinutes(10)));

        assertThatThrownBy(() -> engine.delegateSubAgent(agent, "prompt", "step", request, true))
                .isInstanceOf(DelegationWaitException.class)
                .satisfies(error -> {
                    var wait = (DelegationWaitException) error;
                    assertThat(wait.childSessionId()).isEqualTo("child");
                    assertThat(wait.childContinuationId()).isEqualTo("child-c1");
                });
    }
}
