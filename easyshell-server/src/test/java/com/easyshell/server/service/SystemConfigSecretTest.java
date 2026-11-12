package com.easyshell.server.service;

import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.SystemConfigRequest;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.impl.SystemConfigServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemConfigSecretTest {
    @Test
    void globalConfigListingDoesNotReturnProviderCredentials() {
        var repository = mock(SystemConfigRepository.class);
        var service = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));
        var secret = new SystemConfig();
        secret.setConfigKey("ai.openai.api-key");
        secret.setConfigValue("private-provider-credential");
        var normal = new SystemConfig();
        normal.setConfigKey("server.external-url");
        normal.setConfigValue("https://example.test");
        when(repository.findAll()).thenReturn(List.of(secret, normal));
        var result = service.findAll();
        assertEquals("***", result.get(0).getConfigValue());
        assertEquals("https://example.test", result.get(1).getConfigValue());
        assertEquals("private-provider-credential", secret.getConfigValue());
    }

    @Test
    void editingMaskedSecretCannotReplaceCredentialWithPlaceholder() {
        var repository = mock(SystemConfigRepository.class);
        var service = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));
        var request = new SystemConfigRequest();
        request.setConfigKey("ai.openai.api-key");
        request.setConfigValue("***");
        assertEquals(400, assertThrows(BusinessException.class, () -> service.save(request)).getCode());
        verifyNoInteractions(repository);
    }
}
