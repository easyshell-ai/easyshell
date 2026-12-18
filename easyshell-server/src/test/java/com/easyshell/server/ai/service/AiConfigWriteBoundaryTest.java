package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.controller.AiConfigController;
import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.ai.model.dto.AiTestRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.SettingCatalog;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiConfigWriteBoundaryTest {
    @Test void savedPromptsAreSeparateFromShippedTextAndDoNotReactivateLegacyRules() throws Exception {
        var repository = mock(SystemConfigRepository.class);
        var api = controller(repository, mock(CryptoUtils.class), mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        assertEquals(com.easyshell.server.ai.chat.BuiltinPrompt.catalog(), api.builtinPrompts().getData());
        verifyNoInteractions(repository);
        var base = prompt("ai.prompt.base", "custom base");
        var retired = prompt("ai.orchestrator.system-prompt-override", "old prompt");
        when(repository.savedPromptSettings()).thenReturn(java.util.List.of(base, retired,
                prompt("ai.prompt.task.old", "token=synthetic-value"), prompt("ai.prompt.task.password", "private"),
                prompt("ai.workspace.agent.expert", "separate"), prompt("AI.PROMPT.BASE", "alias")));
        var saved = api.savedPrompts().getData();
        assertEquals(4, saved.size());
        assertEquals(AiConfigController.PromptScope.PRIMARY_BASE, saved.get(0).scope());
        assertEquals("custom base", saved.get(0).content());
        assertTrue(saved.subList(1, 4).stream().allMatch(item -> item.scope() == AiConfigController.PromptScope.NOT_APPLIED));
        assertFalse(saved.toString().contains("synthetic-value"));
        assertEquals("***", saved.get(3).content());
        when(repository.findByConfigKey(retired.getConfigKey())).thenReturn(java.util.Optional.of(retired));
        var request = new ObjectMapper().readValue("""
                {"enabled":true,"orchestrator":{"systemPromptOverride":"old prompt"}}
                """, AiConfigSaveRequest.class);
        var auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(1L);
        api.saveConfig(request, auth, mock(HttpServletRequest.class));
        verify(repository, never()).save(same(retired));
        request.getOrchestrator().setSystemPromptOverride("new prompt");
        assertThrows(BusinessException.class, () -> api.saveConfig(request, auth, mock(HttpServletRequest.class)));
    }

    private static com.easyshell.server.model.entity.SystemConfig prompt(String key, String value) {
        var row = new com.easyshell.server.model.entity.SystemConfig();
        row.setConfigKey(key);
        row.setConfigValue(value);
        return row;
    }

    @Test void configurationReadsOneBatchWithoutRetiredSettingsOrPrompts() throws Exception {
        var repository = mock(SystemConfigRepository.class);
        when(repository.valuesFor(anySet())).thenAnswer(call -> {
            Set<String> keys = call.getArgument(0);
            assertEquals(61, keys.size(), "8 general, embedding and memory fields, 28 provider fields, 25 channel fields");
            var rows = new HashMap<String, String>();
            for (String key : keys) {
                assertFalse(key.startsWith("ai.prompt.") || key.startsWith("ai.orchestrator.")
                        || key.startsWith("ai.quota."), key);
                assertFalse(Set.of("ai.channel.discord.guild-id", "ai.github-copilot.oauth-token",
                        "ai.github-copilot.api-key", "ai.ollama.api-key").contains(key), key);
                rows.put(key, SettingCatalog.secret(key) ? "synthetic-ciphertext" : "17");
            }
            rows.replace("ai.enabled", "false");
            SettingCatalog.CHANNEL_KEYS.keySet().forEach(id -> rows.replace("ai.channel." + id + ".enabled", "true"));
            return rows;
        });
        var crypto = mock(CryptoUtils.class);
        var config = controller(repository, crypto, mock(ChatModelFactory.class), mock(CopilotAuthService.class))
                .getConfig().getData();
        verify(repository, only()).valuesFor(anySet());
        verifyNoInteractions(crypto);
        assertFalse(config.isEnabled());
        assertEquals("17", config.getDefaultProvider());
        assertEquals(List.of("openai", "anthropic", "gemini", "ollama", "github-copilot"),
                List.copyOf(config.getProviders().keySet()));
        config.getProviders().forEach((id, provider) -> {
            assertEquals("17", provider.getBaseUrl(), id);
            assertEquals("17", provider.getModel(), id);
            assertEquals(17.0, provider.getTemperature(), id);
            assertEquals(17.0, provider.getTopP(), id);
            assertEquals(17, provider.getMaxTokens(), id);
            assertEquals(Set.of("ollama", "github-copilot").contains(id) ? "" : "***", provider.getApiKey(), id);
        });
        assertEquals("17", config.getEmbedding().getProvider());
        assertEquals("17", config.getEmbedding().getModel());
        assertEquals("***", config.getEmbedding().getApiKey());
        assertEquals("17", config.getEmbedding().getBaseUrl());
        assertFalse(config.getOrchestrator().isSopEnabled());
        assertFalse(config.getOrchestrator().isMemoryEnabled());
        assertEquals(SettingCatalog.CHANNEL_KEYS.keySet(), config.getChannels().keySet());
        SettingCatalog.CHANNEL_KEYS.forEach((channel, keys) -> {
            var actual = config.getChannels().get(channel);
            assertTrue(actual.isEnabled(), channel);
            keys.forEach(key -> assertEquals(SettingCatalog.CHANNEL_SECRETS.contains(key) ? "***" : "17",
                    actual.getSettings().get(key), channel + "." + key));
        });
        String json = new ObjectMapper().writeValueAsString(config);
        assertFalse(json.contains("synthetic-ciphertext"));
        assertFalse(json.contains("\"quota\""));
        assertFalse(json.contains("\"maxIterations\""));
        assertFalse(json.contains("\"maxToolCalls\""));
        assertFalse(json.contains("\"maxConsecutiveErrors\""));
        assertFalse(json.contains("\"channelContext\""));
        assertFalse(json.contains("\"guild-id\""));
        assertFalse(json.contains("systemPromptOverride"));
        assertTrue(json.contains("\"maxTokens\":17"));
    }

    @Test void configurationUsesFreshValuesAndPreservesFieldSpecificDefaults() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.valuesFor(anySet())).thenReturn(Map.of()).thenReturn(Map.of(
                "ai.enabled", "FALSE", "ai.default.provider", "gemini",
                "ai.gemini.api-key", " ", "ai.gemini.temperature", "0.25",
                "ai.gemini.top-p", "invalid", "ai.gemini.max-tokens", "invalid",
                "ai.memory.sop-enabled", "1", "ai.memory.enabled", "false",
                "ai.channel.telegram.enabled", "true", "ai.channel.discord.enabled", "TRUE"));
        var api = controller(repository, mock(CryptoUtils.class), mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var defaults = api.getConfig().getData();
        assertTrue(defaults.isEnabled());
        assertNull(defaults.getDefaultProvider());
        assertEquals("openai", defaults.getEmbedding().getProvider());
        assertEquals("", defaults.getEmbedding().getApiKey());
        assertTrue(defaults.getOrchestrator().isSopEnabled());
        assertTrue(defaults.getOrchestrator().isMemoryEnabled());
        assertEquals("", defaults.getChannels().get("telegram").getSettings().get("bot-token"));

        var updated = api.getConfig().getData();
        assertFalse(updated.isEnabled());
        assertEquals("gemini", updated.getDefaultProvider());
        var provider = updated.getProviders().get("gemini");
        assertEquals("", provider.getApiKey());
        assertEquals(0.25, provider.getTemperature());
        assertNull(provider.getTopP());
        assertNull(provider.getMaxTokens());
        assertTrue(updated.getOrchestrator().isSopEnabled());
        assertFalse(updated.getOrchestrator().isMemoryEnabled());
        assertTrue(updated.getChannels().get("telegram").isEnabled());
        assertFalse(updated.getChannels().get("discord").isEnabled());
        verify(repository, times(2)).valuesFor(anySet());
        verifyNoMoreInteractions(repository);
    }

    @Test void customAndGenericReadsWithholdHeadersAndEmbeddedCredentials() {
        var repository = mock(SystemConfigRepository.class);
        var api = controller(repository, mock(CryptoUtils.class), mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var generic = new com.easyshell.server.service.impl.SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));
        var rows = java.util.List.of(prompt("ai.prompt.base", "line\nAuthorization: Basic private-value"),
                prompt("ai.prompt.task.legacy", "{\"headers\":{\"Cookie\":\"id=private-value\"}}"),
                prompt("ai.prompt.task.headers", "[{\"name\":\"Cookie\",\"value\":\"session=private-value\"}]"),
                prompt("ai.prompt.task.auth", "{\"value\":\"private-value\",\"name\":\"Authorization\"}"),
                prompt("ai.orchestrator.system-prompt-override", "https://user:private-value@example.test/path"));
        when(repository.savedPromptSettings()).thenReturn(rows);
        when(repository.findByConfigGroup("ai")).thenReturn(rows);
        when(repository.findAll()).thenReturn(rows);
        assertTrue(api.savedPrompts().getData().stream().allMatch(item -> "***".equals(item.content())));
        assertTrue(generic.findByGroup("ai").stream().allMatch(item -> "***".equals(item.getConfigValue())));
        assertTrue(generic.findAll().stream().noneMatch(item -> String.valueOf(item.getConfigValue()).contains("private-value")));
        for (var row : rows) {
            when(repository.findByConfigKey(row.getConfigKey())).thenReturn(java.util.Optional.of(row));
            assertEquals("***", generic.findByKey(row.getConfigKey()).getConfigValue());
            assertTrue(row.getConfigValue().contains("private-value"));
        }
    }

    @Test void legacyDiscordGuildMayOnlyBeEchoedAndIsNeverWritten() {
        var repository = mock(SystemConfigRepository.class);
        var stored = new com.easyshell.server.model.entity.SystemConfig();
        stored.setConfigValue("123");
        when(repository.findByConfigKey("ai.channel.discord.guild-id")).thenReturn(java.util.Optional.of(stored));
        var controller = controller(repository, mock(CryptoUtils.class), mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var request = new AiConfigSaveRequest();
        request.setEnabled(true);
        var discord = new AiConfigSaveRequest.ChannelConfig();
        request.setChannels(Map.of("discord", discord));
        var auth = mock(Authentication.class);
        when(auth.getPrincipal()).thenReturn(1L);
        discord.setSettings(Map.of("guild-id", "0123"));
        assertThrows(BusinessException.class, () -> controller.saveConfig(request, auth, mock(HttpServletRequest.class)));
        verify(repository, never()).save(any());
        discord.setSettings(Map.of("guild-id", "123"));
        controller.saveConfig(request, auth, mock(HttpServletRequest.class));
        verify(repository, times(1)).save(argThat(row -> "ai.enabled".equals(row.getConfigKey())));
        verify(repository, never()).save(same(stored));
    }

    @Test void literalAsterisksInNewCredentialsAndNonsecretChannelStringsArePersisted() {
        var repository = mock(SystemConfigRepository.class);
        var crypto = mock(CryptoUtils.class);
        when(crypto.encrypt("new***credential")).thenReturn("synthetic-ciphertext");
        var controller = controller(repository, crypto, mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var request = new AiConfigSaveRequest(); request.setEnabled(true);
        var provider = new AiConfigSaveRequest.ProviderConfig(); provider.setApiKey("new***credential");
        request.setProviders(Map.of("openai", provider));
        var channel = new AiConfigSaveRequest.ChannelConfig();
        channel.setSettings(Map.of("allowed-chat-ids", "literal***text"));
        request.setChannels(Map.of("telegram", channel));
        var auth = mock(Authentication.class); when(auth.getPrincipal()).thenReturn(1L);
        controller.saveConfig(request, auth, mock(HttpServletRequest.class));
        var saved = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.model.entity.SystemConfig.class);
        verify(repository, times(3)).save(saved.capture());
        assertTrue(saved.getAllValues().stream().anyMatch(row -> "literal***text".equals(row.getConfigValue())));
        verify(crypto).encrypt("new***credential");
    }

    @Test void mixedRequestWithOrphanMaskRejectsBeforeAnyWriteOrEncryption() {
        var repository = mock(SystemConfigRepository.class);
        var crypto = mock(CryptoUtils.class);
        var request = new AiConfigSaveRequest(); request.setEnabled(true);
        var provider = new AiConfigSaveRequest.ProviderConfig(); provider.setApiKey("new***credential");
        request.setProviders(Map.of("openai", provider));
        var channel = new AiConfigSaveRequest.ChannelConfig(); channel.setSettings(Map.of("bot-token", "***"));
        request.setChannels(Map.of("telegram", channel));
        var auth = mock(Authentication.class); when(auth.getPrincipal()).thenReturn(1L);
        assertThrows(BusinessException.class, () -> controller(repository, crypto, mock(ChatModelFactory.class), mock(CopilotAuthService.class))
                .saveConfig(request, auth, mock(HttpServletRequest.class)));
        verify(repository, never()).save(any()); verifyNoInteractions(crypto);
    }

    @Test void unsupportedConnectionUrlIsRejectedBeforeCredentialsOrCopilotToken() {
        for (String provider : java.util.List.of("anthropic", "github-copilot")) {
            var repository = mock(SystemConfigRepository.class);
            var enabled = new com.easyshell.server.model.entity.SystemConfig(); enabled.setConfigValue("true");
            when(repository.findByConfigKey("ai.enabled")).thenReturn(java.util.Optional.of(enabled));
            var crypto = mock(CryptoUtils.class); var copilot = mock(CopilotAuthService.class);
            var request = new AiTestRequest(); request.setProvider(provider); request.setBaseUrl("https://changed.invalid");
            var result = controller(repository, crypto, mock(ChatModelFactory.class), copilot).testConnection(request);
            assertFalse(result.getData().isSuccess());
            assertTrue(result.getData().getMessage().contains("base-url"));
            verifyNoInteractions(crypto, copilot);
        }
    }

    @Test void supportedCredentialWriteEncryptsSyntheticValueAndDoesNotPersistReadonlyEcho() {
        var repository = mock(SystemConfigRepository.class);
        var crypto = mock(CryptoUtils.class);
        when(crypto.encrypt("synthetic-only-key")).thenReturn("synthetic-ciphertext");
        var controller = controller(repository, crypto, mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var request = new AiConfigSaveRequest(); request.setEnabled(true);
        var provider = new AiConfigSaveRequest.ProviderConfig(); provider.setApiKey("synthetic-only-key");
        request.setProviders(Map.of("openai", provider));
        var embedding = new AiConfigSaveRequest.EmbeddingConfig(); embedding.setBaseUrl("");
        request.setEmbedding(embedding);
        var auth = mock(Authentication.class); when(auth.getPrincipal()).thenReturn(1L);
        controller.saveConfig(request, auth, mock(HttpServletRequest.class));
        var saved = org.mockito.ArgumentCaptor.forClass(com.easyshell.server.model.entity.SystemConfig.class);
        verify(repository, times(2)).save(saved.capture());
        assertEquals("synthetic-ciphertext", saved.getAllValues().stream()
                .filter(row -> row.getConfigKey().equals("ai.openai.api-key")).findFirst().orElseThrow().getConfigValue());
        assertTrue(saved.getAllValues().stream().noneMatch(row -> row.getConfigKey().equals("ai.chat.timeout")
                || row.getConfigKey().equals("ai.quota.max-tokens")));
    }

    @Test void disabledConnectionTestDoesNotConstructModelDecryptOrExchangeToken() {
        var repository = mock(SystemConfigRepository.class);
        var disabled = new com.easyshell.server.model.entity.SystemConfig();
        disabled.setConfigValue("false");
        when(repository.findByConfigKey("ai.enabled")).thenReturn(java.util.Optional.of(disabled));
        var crypto = mock(CryptoUtils.class);
        var models = mock(ChatModelFactory.class);
        var copilot = mock(CopilotAuthService.class);
        var controller = controller(repository, crypto, models, copilot);
        var request = new AiTestRequest(); request.setProvider("github-copilot");
        assertThrows(BusinessException.class, () -> controller.testConnection(request));
        verifyNoInteractions(crypto, models, copilot);
        verify(repository, never()).save(any());
    }

    @Test void invalidLaterFieldRejectsWholeFormBeforeEncryptionOrWrites() {
        var repository = mock(SystemConfigRepository.class);
        var crypto = mock(CryptoUtils.class);
        var controller = controller(repository, crypto, mock(ChatModelFactory.class), mock(CopilotAuthService.class));
        var request = new AiConfigSaveRequest(); request.setEnabled(true);
        var provider = new AiConfigSaveRequest.ProviderConfig(); provider.setApiKey("synthetic-only-key");
        request.setProviders(Map.of("openai", provider));
        provider.setMaxTokens(0);
        var auth = mock(Authentication.class); when(auth.getPrincipal()).thenReturn(1L);
        assertTrue(assertThrows(BusinessException.class,
                () -> controller.saveConfig(request, auth, mock(HttpServletRequest.class))).getMessage().contains("ai.openai.max-tokens"));
        verifyNoInteractions(crypto);
        verify(repository, never()).save(any());
    }

    static AiConfigController controller(SystemConfigRepository repository, CryptoUtils crypto,
                                         ChatModelFactory models, CopilotAuthService copilot) {
        var writer = new com.easyshell.server.ai.config.AiCredentialWriter(repository, crypto);
        return new AiConfigController(repository, crypto, models, mock(AuditLogService.class),
                mock(AiConfigRefreshService.class), new ObjectMapper(), mock(ChannelMessageRouter.class), copilot,
                mock(com.easyshell.server.ai.service.ProviderModelDiscoveryService.class),
                mock(com.easyshell.server.ai.service.ProviderConnectionService.class), writer);
    }
}
