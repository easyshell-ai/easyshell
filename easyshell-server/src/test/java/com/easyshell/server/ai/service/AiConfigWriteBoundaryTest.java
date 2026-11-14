package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.controller.AiConfigController;
import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.ai.model.dto.AiTestRequest;
import com.easyshell.server.ai.security.AiQuotaService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiConfigWriteBoundaryTest {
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
        var quota = new AiConfigSaveRequest.QuotaConfig(); quota.setChatTimeout(120); quota.setMaxTokens(4096);
        request.setQuota(quota);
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
        var quota = new AiConfigSaveRequest.QuotaConfig(); quota.setChatTimeout(999);
        request.setQuota(quota);
        var auth = mock(Authentication.class); when(auth.getPrincipal()).thenReturn(1L);
        assertTrue(assertThrows(BusinessException.class,
                () -> controller.saveConfig(request, auth, mock(HttpServletRequest.class))).getMessage().contains("ai.chat.timeout"));
        verifyNoInteractions(crypto);
        verify(repository, never()).save(any());
    }

    static AiConfigController controller(SystemConfigRepository repository, CryptoUtils crypto,
                                         ChatModelFactory models, CopilotAuthService copilot) {
        var metadata = mock(com.easyshell.server.ai.team.credential.AiTeamCredentialRepository.class);
        var row = new com.easyshell.server.ai.team.credential.AiTeamCredentialMetadata();
        row.setConfigKey("ai.openai.api-key");
        row.setCredentialRef("00000000-0000-4000-8000-000000000001");
        when(metadata.lockByConfigKey("ai.openai.api-key")).thenReturn(java.util.Optional.of(row));
        var writer = new com.easyshell.server.ai.team.credential.AiTeamCredentialWriter(metadata, repository, crypto);
        return new AiConfigController(repository, crypto, models, mock(AuditLogService.class), mock(AiQuotaService.class),
                mock(AiConfigRefreshService.class), new ObjectMapper(), mock(ChannelMessageRouter.class), copilot, writer);
    }
}
