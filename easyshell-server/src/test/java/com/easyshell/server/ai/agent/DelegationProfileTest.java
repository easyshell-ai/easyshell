package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelegationProfileTest {
    private final AgentDefinitionSettingsService settings = mock(AgentDefinitionSettingsService.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final AiToolContext context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());
    private final AgentExecutionResolver resolver = new AgentExecutionResolver(settings);
    private final DelegateTaskTool tool = new DelegateTaskTool(resolver, service).forContext(context);

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void allProfilesDelegateOnlyThreeSlotsWithoutLegacyRepositoryAccess(String profile) {
        when(service.delegate(eq(context), any(), eq("private description"), eq("private prompt")))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "RUNNING", ""));
        try (var spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().setActiveProfiles(profile);
            spring.getBeanFactory().registerSingleton("settings", settings);
            spring.getBeanFactory().registerSingleton("delegations", service);
            spring.register(AgentExecutionResolver.class, DelegateTaskTool.class);
            spring.refresh();
            var bound = spring.getBean(DelegateTaskTool.class).forContext(context);
            for (String key : AgentDefinitionCatalog.KEYS) {
                when(settings.resolve(key)).thenReturn(AgentDefinitionCatalog.defaults(key));
                assertThat(bound.delegateTask(key, "private description", "private prompt")).contains("child");
            }
        }
        var captured = org.mockito.ArgumentCaptor.forClass(AgentDefinition.class);
        verify(service, times(3)).delegate(same(context), captured.capture(), eq("private description"), eq("private prompt"));
        assertThat(captured.getAllValues()).extracting(AgentDefinition::getName).containsExactlyElementsOf(AgentDefinitionCatalog.KEYS);
        verifyNoMoreInteractions(service);
    }

    @ParameterizedTest @NullSource
    @ValueSource(strings = {"planner", "reviewer", "execute", "orchestrator", "analyze", "explore",
            "resource-host", "resource-cluster", "old-custom", "", "Expert", " expert "})
    void aliasesAndCustomDefinitionsAreNotPublicToolChoices(String name) {
        assertThat(resolver.delegation(name)).isNull();
        assertThat(tool.delegateTask(name, "private description", "private prompt"))
                .contains("\"reason\":\"INVALID_AGENT_SLOT\"", "\"executed\":false",
                        "\"slots\":[\"expert\",\"operations\",\"security\"]")
                .doesNotContain("old-custom", "resource-host", "resource-cluster");
        verifyNoInteractions(service, settings);
    }

    @Test void settingsFailureIsNotAnUnknownSubmission() {
        when(settings.resolve("expert")).thenThrow(new IllegalStateException("private settings"));
        assertThat(tool.delegateTask("expert", "task", "prompt"))
                .contains("\"status\":\"UNAVAILABLE\"", "\"executed\":false", "\"retryable\":true")
                .doesNotContain("private settings");
        verifyNoInteractions(service);
    }

    @Test void laterDelegationUsesCurrentSettingsWithoutChangingTheFirstSnapshot() {
        var first = AgentDefinitionCatalog.defaults("expert");
        when(settings.resolve("expert")).thenReturn(first,
                new AgentDefinitionCatalog.Slot("expert", "new", "new instructions", null, null, true, true));
        var frozen = resolver.delegation("expert");
        assertThat(resolver.delegation("expert").getSystemPrompt()).isEqualTo("new instructions");
        assertThat(frozen.getSystemPrompt()).isEqualTo(first.systemPrompt());
        verify(settings, times(2)).resolve("expert");
    }

    @Test void primaryOnlySlotCannotStartAChild() {
        when(settings.resolve("expert")).thenReturn(
                new AgentDefinitionCatalog.Slot("expert", "name", "prompt", null, null, true, false));
        assertThat(tool.delegateTask("expert", "task", "prompt")).contains("\"executed\":false");
        verifyNoInteractions(service);
    }

    @Test void crossSlotSnapshotIsRejectedBeforeSubmission() {
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("security"));
        assertThat(tool.delegateTask("expert", "task", "prompt")).contains("\"executed\":false");
        verifyNoInteractions(service);
    }
}
