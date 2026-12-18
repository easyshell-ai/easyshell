package com.easyshell.server.ai.service;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatModelFactoryResolvedModelTest {
    @Test void legacyWindowAndResponseLimitAreVisibleToTheFinalRequest() {
        var config = mock(com.easyshell.server.ai.config.AgenticConfigService.class);
        when(config.getInt("ai.openai.context-window", -1)).thenReturn(16000);
        var factory = spy(new ChatModelFactory(null, null, config, null));
        var model = new CopilotResponsesChatModel("https://example.invalid", "test", "fixture", 1024);
        doReturn(model).when(factory).getChatModel("openai", "requested");
        var resolved = factory.resolveModel("openai", "requested");
        assertThat(resolved.capabilities().contextWindow()).isEqualTo(16000);
        assertThat(ChatModelFactory.toolChatOptions(resolved.chatModel(), java.util.List.of()).getMaxTokens()).isEqualTo(1024);
    }

    @Test void catalogRefreshReusesClientButNotItsPreviousLimits() {
        var connections = mock(ProviderConnectionService.class);
        var factory = new ChatModelFactory(null, null, null, null, connections, mock(ModelOutboundPolicy.class));
        var limits = new ModelCapabilities(0, 64000, 2048, false, true, null);
        when(connections.resolveRuntime("conn_a", "alternate")).thenReturn(runtime(ModelCapabilities.UNKNOWN), runtime(limits));
        var previous = factory.resolveModel("conn_a", "alternate");
        var current = factory.resolveModel("conn_a", "alternate");
        assertThat(current.chatModel()).isSameAs(previous.chatModel());
        assertThat(previous.capabilities()).isEqualTo(ModelCapabilities.UNKNOWN);
        assertThat(current.capabilities()).isEqualTo(limits);
        assertThat(factory.getContextWindowSize("conn_a", "alternate")).isEqualTo(64000);
        verify(connections, never()).resolveRuntime("conn_a", null);
    }

    private static ProviderConnectionService.Runtime runtime(ModelCapabilities capabilities) {
        return new ProviderConnectionService.Runtime("conn_a", "A", "OPENAI_CHAT_COMPATIBLE", "API_KEY",
                "https://example.invalid/v1", "fixture", 1, "alternate", null, null, null, capabilities);
    }

    @Test void inheritedIdentityIsFrozenAtConstructionAndCacheInvalidationRefreshesIt() {
        var factory = spy(new ChatModelFactory(null, null, null, null));
        doReturn("openai").when(factory).getConfigValue("ai.default.provider", "openai");
        doReturn("step-5-preview").when(factory).getConfigValue("ai.openai.model", "gpt-4o");
        var model = mock(ChatModel.class);
        doReturn(model).when(factory).getChatModel("openai", "step-5-preview");
        var resolved = factory.resolveModel(null, null);
        assertThat(resolved.provider()).isEqualTo("openai");
        assertThat(resolved.model()).isEqualTo("step-5-preview");
        assertThat(resolved.chatModel()).isSameAs(model);
        assertThat(factory.resolveModel(null, null)).isSameAs(resolved);
        factory.invalidateCache();
        assertThat(factory.resolveModel(null, null)).isNotSameAs(resolved);
        assertThat(resolved.model()).isEqualTo("step-5-preview");
    }

    @Test void constructedDefaultOptionsTakePrecedenceAndMissingOptionsKeepExplicitRequest() {
        var factory = spy(new ChatModelFactory(null, null, null, null));
        var model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(ChatOptions.builder().model("constructed-model").build());
        doReturn(model).when(factory).getChatModel("openai", "requested-model");
        assertThat(factory.resolveModel("openai", "requested-model").model()).isEqualTo("constructed-model");
        when(model.getDefaultOptions()).thenReturn(null);
        factory.invalidateCache();
        assertThat(factory.resolveModel("openai", "requested-model").model()).isEqualTo("requested-model");
    }
}
