package com.easyshell.server.service;

import com.easyshell.server.ai.config.AiConfigRefreshService;
import com.easyshell.server.ai.config.AiSettingsRequestPolicy;
import com.easyshell.server.ai.model.dto.AiConfigSaveRequest;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.SystemConfigRequest;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.service.impl.SystemConfigServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SettingsPolicyTest {
    @Test void databaseAliasesUseTheRequestedAgentKey() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey(AgentConfigService.KEY_HEARTBEAT))
                .thenReturn(Optional.of(row("AGENT.HEARTBEAT.INTERVAL  ", "120")));
        var service = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));
        assertEquals(Map.of(AgentConfigService.KEY_HEARTBEAT, "120"), service.getAgentConfig());
    }

    static Stream<String> protectedKeys() {
        return SettingCatalog.definitions().stream().filter(d -> !d.writeSurfaces().contains("GENERIC"))
                .map(d -> d.key());
    }

    @ParameterizedTest @MethodSource("protectedKeys")
    void genericMutationsCannotTouchProtectedKeysRegardlessOfGroup(String key) {
        var repository = mock(SystemConfigRepository.class);
        var refresh = mock(AiConfigRefreshService.class);
        var service = new SystemConfigServiceImpl(repository, refresh);
        var row = row(key, "synthetic-stored-value");
        row.setConfigGroup("agent");
        when(repository.findById(1L)).thenReturn(Optional.of(row));
        assertThrows(BusinessException.class, () -> service.save(request(key, "synthetic-input")));
        assertThrows(BusinessException.class, () -> service.update(1L, request("agent.heartbeat.interval", "30")));
        assertThrows(BusinessException.class, () -> service.delete(1L));
        var ordinary = row("agent.heartbeat.interval", "30");
        when(repository.findById(2L)).thenReturn(Optional.of(ordinary));
        assertThrows(BusinessException.class, () -> service.update(2L, request(key, "synthetic-input")));
        assertEquals(key, row.getConfigKey());
        assertEquals("synthetic-stored-value", row.getConfigValue());
        verify(repository, never()).save(any());
        verify(repository, never()).deleteById(any());
        verifyNoInteractions(refresh);
    }

    @Test void agentExportIsExactAllowlistNotGroupBased() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.findByConfigKey("agent.heartbeat.interval")).thenReturn(Optional.of(row("agent.heartbeat.interval", "42")));
        var service = new SystemConfigServiceImpl(repository, mock(AiConfigRefreshService.class));
        assertEquals(Map.of("agent.heartbeat.interval", "42"), service.getAgentConfig());
        verify(repository, never()).findByConfigGroup(any());
    }

    @ParameterizedTest
    @CsvSource({
            "ai.planning.enabled, true",
            "ai.plan.failure-strategy, skip",
            "ai.plan.max-step-retries, 0",
            "ai.review.always, true",
            "ai.dag.max-concurrent-steps, 5",
            "ai.adaptive.classifier-use-llm, true"
    })
    void existingChatAutomationSettingsCannotBeReactivatedOrDeleted(String key, String value) {
        var repository = mock(SystemConfigRepository.class);
        var refresh = mock(AiConfigRefreshService.class);
        var service = new SystemConfigServiceImpl(repository, refresh);
        var stored = row(key, value);
        when(repository.findById(1L)).thenReturn(Optional.of(stored));
        when(repository.findByConfigKey(key)).thenReturn(Optional.of(stored));

        assertEquals(value, service.findByKey(key).getConfigValue());
        assertThrows(BusinessException.class, () -> service.save(request(key, value)));
        assertThrows(BusinessException.class, () -> service.update(1L, request("agent.heartbeat.interval", "30")));
        assertThrows(BusinessException.class, () -> service.delete(1L));
        assertThrows(BusinessException.class, () -> SettingCatalog.validateDedicated(key, value, value));
        verify(repository, never()).save(any());
        verify(repository, never()).deleteById(any());
        verifyNoInteractions(refresh);
    }

    @Test void legacySopScheduleRemainsReadableButCannotBeApplied() {
        String key = "ai.sop.extraction-cron";
        String value = "0 15 4 * * ?";
        var definition = SettingCatalog.definition(key);
        assertEquals("UNSUPPORTED", definition.supportStatus());
        assertEquals("NOT_APPLIED", definition.applicationTiming());
        assertEquals("diagnostic", definition.visibility());
        assertNull(definition.defaultValue());
        assertTrue(definition.writeSurfaces().isEmpty());

        var repository = mock(SystemConfigRepository.class);
        var refresh = mock(AiConfigRefreshService.class);
        var service = new SystemConfigServiceImpl(repository, refresh);
        when(repository.findByConfigKey(key)).thenReturn(Optional.of(row(key, value)));
        assertEquals(value, service.findByKey(key).getConfigValue());
        SettingCatalog.validateDedicated(key, value, value);
        SettingCatalog.validateDedicated(key, "0 0 3 * * ?", null);
        assertThrows(BusinessException.class, () -> SettingCatalog.validateDedicated(key, "0 0 3 * * ?", value));
        assertThrows(BusinessException.class, () -> service.save(request(key, value)));
        verify(repository, never()).save(any());
        verifyNoInteractions(refresh);
    }

    @Test void fullFormReadOnlyEchoIsAcceptedButAttemptedChangeRejectsWholeForm() throws Exception {
        var repository = mock(SystemConfigRepository.class);
        var request = new ObjectMapper().readValue("""
                {"enabled":true,
                 "embedding":{"provider":"openai","model":"","baseUrl":""},
                 "orchestrator":{"sopEnabled":true,"systemPromptOverride":""},
                 "channelContext":{"contextMode":"persistent","sessionTimeout":30,"defaultProvider":"","defaultModel":""}}
                """, AiConfigSaveRequest.class);
        AiSettingsRequestPolicy.validate(request, repository);
        request.getChannelContext().setSessionTimeout(31);
        assertTrue(assertThrows(BusinessException.class,
                () -> AiSettingsRequestPolicy.validate(request, repository)).getMessage().contains("ai.channel.session-timeout"));
        verify(repository, never()).save(any());
    }

    @Test void unknownJsonAndMapFieldsAreRejected() {
        var json = new ObjectMapper();
        assertThrows(Exception.class, () -> json.readValue("{\"enabled\":true,\"quota\":{\"typo\":2}}", AiConfigSaveRequest.class));
        var request = new AiConfigSaveRequest();
        request.setEnabled(true);
        request.setProviders(Map.of("unknown", new AiConfigSaveRequest.ProviderConfig()));
        assertThrows(BusinessException.class, () -> AiSettingsRequestPolicy.validate(request, mock(SystemConfigRepository.class)));
    }

    @Test void nonfiniteAndOutOfRangeOptionsAreRejected() {
        for (String value : List.of("NaN", "Infinity", "-0.1", "2.1")) {
            assertThrows(BusinessException.class, () -> SettingCatalog.validate("ai.openai.temperature", value));
        }
        assertThrows(BusinessException.class, () -> SettingCatalog.validate("ai.anthropic.temperature", "1.1"));
        assertThrows(BusinessException.class, () -> SettingCatalog.validate("ai.openai.top-p", "1.1"));
        assertThrows(BusinessException.class, () -> SettingCatalog.validate("ai.openai.max-tokens", "1.5"));
    }

    @Test void modelOutboundAllowlistIsValidatedAsCidrList() {
        SettingCatalog.validate("ai.model-outbound.allowlist", "10.0.0.0/8, 127.0.0.1/32, ::1/128");
        SettingCatalog.validate("ai.model-outbound.allowlist", "");
        assertThrows(BusinessException.class,
                () -> SettingCatalog.validate("ai.model-outbound.allowlist", "10.0.0.0/33"));
        assertThrows(BusinessException.class,
                () -> SettingCatalog.validate("ai.model-outbound.allowlist", "not-a-cidr"));
        assertEquals("advanced", SettingCatalog.definition("ai.model-outbound.allowlist").ownerPage());
        assertEquals("", SettingCatalog.definition("ai.model-outbound.allowlist").defaultValue());
    }

    @Test void refreshOnlyOccursAfterCommitAndNeverOnRollback() {
        var repository = mock(SystemConfigRepository.class);
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        var refresh = mock(AiConfigRefreshService.class);
        var service = new SystemConfigServiceImpl(repository, refresh);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.save(request("ai.openai.model", "synthetic-model"));
            verifyNoInteractions(refresh);
            var callbacks = TransactionSynchronizationManager.getSynchronizations();
            callbacks.forEach(callback -> callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verifyNoInteractions(refresh);
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.save(request("ai.openai.model", "synthetic-model"));
            verifyNoInteractions(refresh);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(refresh).onConfigChanged("ai.openai.model");
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }

    @Test void catalogHasUniqueKeysAndNoPersistedValues() throws Exception {
        var definitions = SettingCatalog.definitions();
        assertEquals(definitions.size(), definitions.stream().map(d -> d.key()).distinct().count());
        String json = new ObjectMapper().writeValueAsString(definitions);
        assertFalse(json.contains("configValue"));
        assertFalse(SettingCatalog.known("ai.orchestrator.max-iterations"));
        assertEquals("UNSUPPORTED", SettingCatalog.definition("task.default.timeout").supportStatus());
        assertFalse(SettingCatalog.known("ai.agent.background-pool-size"));
        var applicability = SettingCatalog.definition("ai.github-copilot.temperature").applicability();
        assertEquals("ai.github-copilot.model", applicability.modelKey());
        assertTrue(applicability.excludedModels().contains("gpt-5.4"));
        assertTrue(applicability.excludedModelPrefixes().contains("o3-"));
        for (String model : applicability.excludedModels()) {
            assertTrue(com.easyshell.server.ai.service.ChatModelFactory.requiresResponsesApi(model)
                    || com.easyshell.server.ai.service.ChatModelFactory.isCopilotReasoningModel(model));
        }
    }

    static SystemConfig row(String key, String value) {
        var row = new SystemConfig(); row.setConfigKey(key); row.setConfigValue(value); return row;
    }
    static SystemConfigRequest request(String key, String value) {
        var request = new SystemConfigRequest(); request.setConfigKey(key); request.setConfigValue(value); return request;
    }
}
