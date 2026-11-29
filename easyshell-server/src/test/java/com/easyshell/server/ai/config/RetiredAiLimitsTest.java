package com.easyshell.server.ai.config;

import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.SettingCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RetiredAiLimitsTest {
    @Test void historicalDatabaseLimitsRemainReadableButCannotBeWrittenOrAdvertised() {
        var repository = mock(SystemConfigRepository.class);
        var reader = new AgenticConfigService(repository, new ObjectMapper());
        for (String key : List.of("ai.quota.daily-limit", "ai.quota.max-tokens", "ai.chat.timeout",
                "ai.orchestrator.max-iterations", "ai.orchestrator.max-tool-calls",
                "ai.planning.max-iterations", "ai.review.max-iterations")) {
            var row = new SystemConfig(); row.setConfigKey(key); row.setConfigValue("17");
            when(repository.findByConfigKey(key)).thenReturn(Optional.of(row));
            assertEquals(17, reader.getInt(key, 100));
            assertFalse(SettingCatalog.known(key));
            assertThrows(BusinessException.class, () -> SettingCatalog.requireGenericWrite(key, "17"));
            assertThrows(BusinessException.class, () -> SettingCatalog.validateDedicated(key, "17", "17"));
        }
        verify(repository, never()).save(any());
    }

    @Test void staleDedicatedPayloadsRejectEvenUnchangedLimits() {
        var json = new ObjectMapper();
        for (String payload : List.of("{\"enabled\":true,\"quota\":{\"dailyLimit\":17}}",
                "{\"enabled\":true,\"orchestrator\":{\"maxIterations\":17}}",
                "{\"enabled\":true,\"orchestrator\":{\"maxToolCalls\":17}}")) {
            assertThrows(Exception.class, () -> json.readValue(payload, AiConfigSaveRequest.class));
        }
    }

    @Test void realOutputContextAndFailureBoundsRemainConfigurable() {
        assertDoesNotThrow(() -> SettingCatalog.requireGenericWrite("ai.openai.max-tokens", "4096"));
        assertDoesNotThrow(() -> SettingCatalog.requireGenericWrite("ai.openai.context-window", "128000"));
        assertDoesNotThrow(() -> SettingCatalog.requireGenericWrite("ai.orchestrator.max-consecutive-errors", "3"));
        assertDoesNotThrow(() -> SettingCatalog.requireGenericWrite("ai.agent.task-timeout-sec", "300"));
    }
}
