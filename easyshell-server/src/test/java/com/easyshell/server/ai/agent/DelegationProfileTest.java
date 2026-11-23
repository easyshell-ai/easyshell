package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.service.AiDelegatedSessionService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DelegationProfileTest {
    private final AgentDefinitionRepository repository = mock(AgentDefinitionRepository.class);
    private final AgentDefinitionSettingsService settings = mock(AgentDefinitionSettingsService.class);
    private final AiDelegatedSessionService service = mock(AiDelegatedSessionService.class);
    private final AiToolContext context = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

    private AgentExecutionResolver resolver(String profile) {
        var environment = new MockEnvironment(); environment.setActiveProfiles(profile);
        var resolver = new AgentExecutionResolver(settings);
        resolver.setEnvironment(environment);
        return resolver;
    }

    private DelegateTaskTool tool(String profile) {
        var environment = new MockEnvironment(); environment.setActiveProfiles(profile);
        var tool = new DelegateTaskTool(repository, mock(BackgroundTaskManager.class), mock(OrchestratorEngine.class), mock(ChatModelFactory.class));
        tool.setEnvironment(environment); tool.setAgentExecutionResolver(resolver(profile)); tool.setDelegatedSessions(service);
        when(service.delegate(eq(context), any(), eq("private description"), eq("private prompt"), eq(false), eq(true)))
                .thenReturn(new AiDelegatedSessionService.Result("child", "run", "COMPLETED", "done"));
        return tool.forContext(context);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void allProfilesDelegateOnlyThreeSlotsWithoutLegacyRepositoryAccess(String profile) {
        var tool = tool(profile);
        for (String key : AgentDefinitionCatalog.KEYS) {
            when(settings.resolve(key)).thenReturn(AgentDefinitionCatalog.defaults(key));
            assertThat(tool.delegateTask(key, "private description", "private prompt", false)).contains("child");
        }
        var captured = org.mockito.ArgumentCaptor.forClass(AgentDefinition.class);
        verify(service, times(3)).delegate(same(context), captured.capture(), eq("private description"), eq("private prompt"), eq(false), eq(true));
        assertThat(captured.getAllValues()).extracting(AgentDefinition::getName).containsExactlyElementsOf(AgentDefinitionCatalog.KEYS);
        verifyNoInteractions(repository);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void aliasesAndCustomDefinitionsAreNotPublicToolChoices(String profile) {
        var tool = tool(profile);
        for (String name : java.util.List.of("planner", "reviewer", "execute", "orchestrator", "analyze", "explore",
                "resource-host", "resource-cluster", "old-custom", "")) {
            assertThat(tool.delegateTask(name, "private description", "private prompt", false))
                    .contains("expert, operations, security").doesNotContain("old-custom", "resource-host", "resource-cluster");
        }
        verifyNoInteractions(repository, service, settings);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void internalAliasesMapToFixedSlotsButNeverCustomRows(String profile) {
        var resolver = resolver(profile);
        assertThat(resolver.allowsLegacyDefinitions()).isFalse();
        var custom = new AgentDefinition(); custom.setName("old-custom");
        for (var alias : AgentDefinitionCatalog.LEGACY_ROLE_MAPPING.entrySet()) {
            when(settings.resolve(alias.getValue())).thenReturn(AgentDefinitionCatalog.defaults(alias.getValue()));
            assertThat(resolver.delegation(alias.getKey(), custom).getName()).isEqualTo(alias.getValue());
        }
        assertThat(resolver.delegation("old-custom", custom)).isNull();
        assertThat(resolver.delegation("resource-host", custom)).isNull();
        assertThat(resolver.delegation(null, custom)).isNull();
        verifyNoInteractions(repository);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void sameSlotSnapshotIsReusedWithoutRereadingSettings(String profile) {
        var resolver = resolver(profile);
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        var frozen = resolver.delegation("expert", null);
        clearInvocations(settings);
        assertThat(resolver.delegation("expert", frozen)).isSameAs(frozen);
        verifyNoInteractions(settings, repository);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void aliasOfSameSlotReusesSnapshotWithoutRereadingSettings(String profile) {
        var resolver = resolver(profile);
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        var frozen = resolver.delegation("expert", null);
        clearInvocations(settings);
        assertThat(resolver.delegation("planner", frozen)).isSameAs(frozen);
        verifyNoInteractions(settings, repository);
    }

    @ParameterizedTest @ValueSource(strings = {"default", "legacy-team", "workspace-final"})
    void crossSlotSnapshotIsRejectedWithoutRereadingSettings(String profile) {
        var resolver = resolver(profile);
        when(settings.resolve("expert")).thenReturn(AgentDefinitionCatalog.defaults("expert"));
        var frozen = resolver.delegation("expert", null);
        clearInvocations(settings);
        assertThat(resolver.delegation("security", frozen)).isNull();
        assertThat(resolver.delegation("reviewer", frozen)).isNull();
        verifyNoInteractions(settings, repository);
    }
}
