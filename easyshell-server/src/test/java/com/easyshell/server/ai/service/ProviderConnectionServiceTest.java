package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.easyshell.server.ai.agent.AgentDefinitionSettingsService.SLOT_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Provider connection resolution")
class ProviderConnectionServiceTest {
    private static final Set<String> SLOT_KEYS = Set.of(SLOT_PREFIX + "expert", SLOT_PREFIX + "operations",
            SLOT_PREFIX + "security");

    @Mock private ProviderConnectionRepository repository;
    @Mock private ProviderModelDiscoveryService discovery;
    @Mock private SystemConfigRepository systemConfigRepository;
    @Mock private CryptoUtils cryptoUtils;
    @Mock private ModelOutboundPolicy modelOutboundPolicy;

    private ProviderConnectionService service;

    @BeforeEach
    void setUp() {
        service = new ProviderConnectionService(repository, discovery, systemConfigRepository,
                cryptoUtils, new ObjectMapper(), modelOutboundPolicy);
    }

    @Test
    void connectionRuntimeUsesItsOwnKeyUrlRevisionAndModelParameters() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 2, true)));
        when(cryptoUtils.decrypt("cipher-a")).thenReturn("key-a");
        when(repository.findModel("conn_a", "model-a")).thenReturn(Optional.of(model(1, "conn_a", "model-a", 8000,
                "{\"temperature\":0.2,\"topP\":0.8,\"maxTokens\":123}")));

        var runtime = service.resolveRuntime("conn_a", "model-a");

        assertThat(runtime).isNotNull();
        assertThat(runtime.connectionId()).isEqualTo("conn_a");
        assertThat(runtime.baseUrl()).isEqualTo("https://a.example/v1");
        assertThat(runtime.apiKey()).isEqualTo("key-a");
        assertThat(runtime.revision()).isEqualTo(2);
        assertThat(runtime.modelId()).isEqualTo("model-a");
        assertThat(runtime.temperature()).isEqualTo(0.2);
        assertThat(runtime.topP()).isEqualTo(0.8);
        assertThat(runtime.maxTokens()).isEqualTo(123);
        assertThat(runtime.contextWindow()).isEqualTo(8000);
    }

    @Test
    void refreshKeepsOperatorLimitsSeparateAndAppliesTheStricterDeclaredBound() throws Exception {
        var discovered = new ModelCapabilities(null, 90000, 2048, false, true, null);
        String metadata = new ObjectMapper().writeValueAsString(discovered);
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 2, true)));
        when(cryptoUtils.decrypt("cipher-a")).thenReturn("fixture");
        when(discovery.discover(any())).thenReturn(List.of(new ProviderModelDiscoveryService.DiscoveredModel("m", "M", discovered)));
        when(repository.lockDiscoveryTarget("conn_a", 2)).thenReturn(true);
        var row = new ProviderConnectionRepository.ModelRow(1L, "conn_a", "m", "M", "PROVIDER", true, false,
                metadata, 32000, 4096, "{\"maxTools\":0}", Instant.now(), Instant.now());
        when(repository.listModels("conn_a", false)).thenReturn(List.of(row));
        when(repository.findModel("conn_a", "m")).thenReturn(Optional.of(row));
        var catalog = service.syncModels("conn_a", 7L);
        verify(repository).upsertDiscoveredModel("conn_a", "m", "M", metadata);
        assertThat(catalog).singleElement().satisfies(model -> {
            assertThat(model.contextWindow()).isEqualTo(32000);
            assertThat(model.maxOutputTokens()).isEqualTo(2048);
        });
        assertThat(service.resolveRuntime("conn_a", "m").capabilities())
                .isEqualTo(new ModelCapabilities(0, 32000, 2048, false, true, null));
    }

    @Test
    void lateDiscoveryCannotReplaceTheCatalogAfterTheEndpointChanged() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 2, true)));
        when(discovery.discover(any())).thenReturn(List.of(new ProviderModelDiscoveryService.DiscoveredModel("old", "Old")));
        when(repository.lockDiscoveryTarget("conn_a", 2)).thenReturn(false);
        assertThatThrownBy(() -> service.syncModels("conn_a", 7L)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(409));
        verify(repository, org.mockito.Mockito.never()).upsertDiscoveredModel(any(), any(), any(), any());
        verify(repository, org.mockito.Mockito.never()).markMissingExcept(any(), any());
        verify(repository, org.mockito.Mockito.never()).setDiscovery(any(), any(), any());
    }

    @Test
    void twoSameProtocolConnectionsNeverShareIdentityOrCredentials() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findConnection("conn_b")).thenReturn(Optional.of(connection("conn_b", "B", 1, true)));
        when(cryptoUtils.decrypt("cipher-a")).thenReturn("key-a");
        when(cryptoUtils.decrypt("cipher-b")).thenReturn("key-b");
        when(repository.findModel("conn_a", "same-model")).thenReturn(Optional.of(model(1, "conn_a", "same-model", null, null)));
        when(repository.findModel("conn_b", "same-model")).thenReturn(Optional.of(model(2, "conn_b", "same-model", null, null)));

        var a = service.resolveRuntime("conn_a", "same-model");
        var b = service.resolveRuntime("conn_b", "same-model");

        assertThat(a.connectionId()).isEqualTo("conn_a");
        assertThat(a.apiKey()).isEqualTo("key-a");
        assertThat(b.connectionId()).isEqualTo("conn_b");
        assertThat(b.apiKey()).isEqualTo("key-b");
        assertThat(a.baseUrl()).isNotEqualTo(b.baseUrl());
    }

    @Test
    void defaultRefAppliesOnlyToInheritanceAndLegacyProvidersStayLegacy() {
        when(systemConfigRepository.findByConfigKey("ai.model-defaults.chat"))
                .thenReturn(Optional.of(config("ai.model-defaults.chat", "conn_a|model-a")));
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "model-a")).thenReturn(Optional.of(model(1, "conn_a", "model-a", null, null)));
        when(cryptoUtils.decrypt(anyString())).thenReturn("key-a");

        assertThat(service.resolveRuntime(null, null).connectionId()).isEqualTo("conn_a");
        assertThat(service.resolveRuntime("default", null).connectionId()).isEqualTo("conn_a");
        assertThat(service.resolveRuntime("openai", "gpt-4o")).isNull();
    }

    @Test
    void staleChatDefaultIsRepairedToAUsableChatModelAndNeverAnEmbeddingModel() {
        when(systemConfigRepository.findByConfigKey("ai.model-defaults.chat"))
                .thenReturn(Optional.of(config("ai.model-defaults.chat", "conn_a|removed-model")));
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "removed-model")).thenReturn(Optional.empty());
        when(repository.listConnections(false)).thenReturn(List.of(
                connection("conn_a", "A", 1, true), connection("conn_b", "B", 1, true)));
        when(repository.modelsForConnections(List.of("conn_a", "conn_b"))).thenReturn(List.of(
                model(1, "conn_a", "text-embedding-3-small", null, "{\"chat\":false}"),
                model(2, "conn_b", "chat-model-a", null, null)));
        when(repository.findConnection("conn_b")).thenReturn(Optional.of(connection("conn_b", "B", 1, true)));
        when(repository.findModel("conn_b", "chat-model-a"))
                .thenReturn(Optional.of(model(2, "conn_b", "chat-model-a", null, null)));
        when(cryptoUtils.decrypt("cipher-b")).thenReturn("key-b");

        var runtime = service.resolveRuntime(null, null);

        assertThat(runtime).isNotNull();
        assertThat(runtime.connectionId()).isEqualTo("conn_b");
        assertThat(runtime.modelId()).isEqualTo("chat-model-a");
    }

    @Test
    void modelDefaultsPersistsTheRepairedChatDefaultButLeavesEmbeddingUntouched() {
        when(systemConfigRepository.findByConfigKey("ai.model-defaults.chat"))
                .thenReturn(Optional.of(config("ai.model-defaults.chat", "conn_a|removed-model")));
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "removed-model")).thenReturn(Optional.empty());
        when(repository.listConnections(false)).thenReturn(List.of(connection("conn_b", "B", 1, true)));
        when(repository.modelsForConnections(List.of("conn_b"))).thenReturn(List.of(model(2, "conn_b", "chat-model-a", null, null)));

        var defaults = service.modelDefaults();

        assertThat(defaults.chat()).isEqualTo("conn_b|chat-model-a");
        verify(systemConfigRepository).save(any(SystemConfig.class));
    }

    @Test
    void disabledConnectionAndUnknownReferenceFailClosed() {
        when(repository.findConnection("conn_off")).thenReturn(Optional.of(connection("conn_off", "Off", 1, false)));
        assertThatThrownBy(() -> service.resolveRuntime("conn_off", "m")).hasMessageContaining("禁用");
        assertThatThrownBy(() -> service.requireProviderReference("conn_missing", "m"))
                .hasMessageContaining("不存在");
        assertThatThrownBy(() -> service.resolveRuntime("random", "m")).hasMessageContaining("不支持");
    }

    @Test
    void requireProviderReferenceAcceptsLegacyAndKnownConnectionModel() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "model-a")).thenReturn(Optional.of(model(1, "conn_a", "model-a", null, null)));
        service.requireProviderReference("openai", "gpt-4o");
        service.requireProviderReference("conn_a", "model-a");
        assertThatThrownBy(() -> service.requireProviderReference("conn_a", "other"))
                .hasMessageContaining("目录");
    }

    @Test
    void archiveIgnoresProviderPrefixesNamesPromptsAndInheritedModels() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(systemConfigRepository.valuesFor(SLOT_KEYS)).thenReturn(Map.of(
                SLOT_PREFIX + "expert", """
                        {"displayName":"conn_a","systemPrompt":"conn_a","modelProvider":"conn_ab","modelName":"conn_a"}
                        """,
                SLOT_PREFIX + "operations", """
                        {"displayName":"Ops","systemPrompt":"conn_a","modelProvider":null,"modelName":null}
                        """,
                SLOT_PREFIX + "security", """
                        {"displayName":"Security","systemPrompt":"conn_a"}
                        """));
        when(repository.archiveConnection("conn_a", 1)).thenReturn(1);

        service.archive("conn_a", 1);

        verify(systemConfigRepository).valuesFor(SLOT_KEYS);
        verify(systemConfigRepository, never()).findAll();
        verify(repository).archiveConnection("conn_a", 1);
    }

    @Test
    void decodedAgentOverrideProtectsItsExactConnectionAndModelOnly() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModelById(1L)).thenReturn(Optional.of(model(1, "conn_a", "chat", null, null)));
        when(repository.findModelById(2L)).thenReturn(Optional.of(model(2, "conn_a", "chat-v2", null, null)));
        when(systemConfigRepository.valuesFor(SLOT_KEYS)).thenReturn(Map.of(SLOT_PREFIX + "security", """
                {"displayName":"Security","systemPrompt":"duties","modelProvider":" conn_\\u0061 ","modelName":" chat "}
                """));

        assertThatThrownBy(() -> service.archive("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
        assertThatThrownBy(() -> service.deleteModel("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
        service.deleteModel("conn_a", 2);

        verify(repository, never()).archiveConnection(anyString(), anyLong());
        verify(repository, never()).deleteModel(1L);
        verify(repository).deleteModel(2L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null", "[]", "{}",
            "{\"displayName\":\"A\",\"systemPrompt\":\"B\"} {}",
            "{\"displayName\":\"A\",\"systemPrompt\":\"B\",\"modelProvider\":12,\"modelName\":\"m\"}",
            "{\"displayName\":\"A\",\"systemPrompt\":\"B\",\"modelProvider\":\"conn_b\"}",
            "{\"displayName\":\"A\",\"systemPrompt\":\"B\",\"modelName\":\"m\"}",
            "{\"displayName\":\"A\",\"systemPrompt\":\"B\",\"modelProvider\":\"conn_a\",\"modelProvider\":\"conn_b\",\"modelName\":\"m\"}"})
    void unreadableAgentSettingsBlockRemoval(String stored) {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModelById(1L)).thenReturn(Optional.of(model(1, "conn_a", "chat", null, null)));
        when(systemConfigRepository.valuesFor(SLOT_KEYS)).thenReturn(Map.of(SLOT_PREFIX + "operations", stored));

        assertThatThrownBy(() -> service.archive("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class, failure -> {
            assertThat(failure.getCode()).isEqualTo(409);
            assertThat(failure.getErrorCode()).isEqualTo("INVALID_WORKSPACE_AGENT_CONFIG");
        });
        assertThatThrownBy(() -> service.deleteModel("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("INVALID_WORKSPACE_AGENT_CONFIG"));
        verify(repository, never()).archiveConnection(anyString(), anyLong());
        verify(repository, never()).deleteModel(anyLong());
    }

    @Test
    void workflowReferenceDoesNotMatchAnIdAsASubstring() {
        when(systemConfigRepository.findByConfigKey(anyString())).thenReturn(Optional.empty());
        when(systemConfigRepository.valuesFor(SLOT_KEYS)).thenReturn(Map.of());
        when(repository.findConnection("12")).thenReturn(Optional.of(connection("12", "A", 1, true)));
        workflowDefinition("{\"nodes\":[{\"config\":{\"provider\":\"123\",\"userPrompt\":\"12\"}}]}");
        when(repository.archiveConnection("12", 1)).thenReturn(1);

        service.archive("12", 1);

        verify(repository).archiveConnection("12", 1);
    }

    @Test
    void workflowReferenceMatchesExactIdAndBlocksArchive() {
        when(systemConfigRepository.findByConfigKey(anyString())).thenReturn(Optional.empty());
        when(systemConfigRepository.valuesFor(SLOT_KEYS)).thenReturn(Map.of());
        when(repository.findConnection("12")).thenReturn(Optional.of(connection("12", "A", 1, true)));
        workflowDefinition("{\"nodes\":[{\"config\":{\"provider\":\"12\"}}]}");

        assertThatThrownBy(() -> service.archive("12", 1))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getCode()).isEqualTo(409));
        verify(repository, org.mockito.Mockito.never())
                .archiveConnection(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());
    }

    private void workflowDefinition(String definition) {
        when(repository.hasWorkflowReference(any())).thenAnswer(call -> {
            java.util.function.Predicate<List<String>> matches = call.getArgument(0);
            return matches.test(List.of(definition));
        });
    }

    @Test
    void privateModelEndpointIsRejectedBeforeDiscovery() {
        doThrow(new BusinessException(400, "blocked by model outbound policy"))
                .when(modelOutboundPolicy).assertAllowed(any(URI.class));

        assertThatThrownBy(() -> service.preview("OLLAMA", "http://127.0.0.1:11434", ""))
                .hasMessageContaining("blocked by model outbound policy");
        verifyNoInteractions(discovery);
    }

    @Test
    void startupMigrationRunsOnlyOnce() {
        when(systemConfigRepository.findByConfigKey(ProviderConnectionService.MIGRATION_MARKER))
                .thenReturn(Optional.of(config(ProviderConnectionService.MIGRATION_MARKER, "1")));
        assertThat(service.migrateLegacyOnce(null)).isEmpty();
        verifyNoInteractions(repository);
    }

    @Test
    void importLegacyCopiesConfiguredProviderAsStableConnection() {
        when(repository.findConnection("conn_legacy_openai"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(connection("conn_legacy_openai", "OpenAI", 1, true)));
        when(repository.findConnection(org.mockito.ArgumentMatchers.argThat(id -> !"conn_legacy_openai".equals(id))))
                .thenReturn(Optional.empty());
        when(repository.findModel(anyString(), anyString())).thenReturn(Optional.empty());
        when(systemConfigRepository.findByConfigKey(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            return Optional.ofNullable(switch (key) {
                case "ai.openai.api-key" -> config(key, "cipher-openai");
                case "ai.openai.model" -> config(key, "legacy-model");
                case "ai.openai.base-url" -> config(key, "https://legacy.example/v1");
                case "ai.openai.temperature" -> config(key, "0.4");
                case "ai.default.provider" -> config(key, "openai");
                case "ai.model-defaults.chat", "ai.model-defaults.embedding" -> null;
                default -> null;
            });
        });
        when(systemConfigRepository.save(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> i.getArgument(0));

        service.importLegacy(9L);

        verify(repository).insertConnection(org.mockito.ArgumentMatchers.eq("conn_legacy_openai"),
                org.mockito.ArgumentMatchers.contains("OpenAI"), org.mockito.ArgumentMatchers.eq("openai"),
                org.mockito.ArgumentMatchers.eq("OPENAI_CHAT_COMPATIBLE"), org.mockito.ArgumentMatchers.eq("API_KEY"),
                org.mockito.ArgumentMatchers.eq("https://legacy.example/v1"),
                org.mockito.ArgumentMatchers.eq("cipher-openai"), org.mockito.ArgumentMatchers.eq(9L));
        verify(repository).addModel(org.mockito.ArgumentMatchers.eq("conn_legacy_openai"),
                org.mockito.ArgumentMatchers.eq("legacy-model"), org.mockito.ArgumentMatchers.eq("legacy-model"),
                org.mockito.ArgumentMatchers.eq("MANUAL"), org.mockito.ArgumentMatchers.eq(true),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.contains("0.4"));
    }

    @Test
    void defaultSeedValuesDoNotCreateFakeLegacyConnections() {
        when(repository.findConnection(anyString())).thenReturn(Optional.empty());
        when(systemConfigRepository.findByConfigKey(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            return Optional.ofNullable(switch (key) {
                case "ai.ollama.base-url" -> config(key, "http://localhost:11434");
                case "ai.ollama.model" -> config(key, "llama3");
                case "ai.github-copilot.model" -> config(key, "gpt-4o");
                default -> null;
            });
        });

        assertThat(service.importLegacy(9L)).isEmpty();

        verify(repository, org.mockito.Mockito.never()).insertConnection(
                anyString(), anyString(), any(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void storedSelectionsCannotBypassTheCurrentChatCatalog() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        for (String id : List.of("disabled", "missing", "text-embedding-3-small", "unavailable")) {
            var row = new ProviderConnectionRepository.ModelRow(1L, "conn_a", id, id, "PROVIDER",
                    !id.equals("disabled"), id.equals("missing"), id.equals("unavailable") ? "{\"chat\":false}" : null,
                    null, null, id.equals("text-embedding-3-small") ? "{\"chat\":false}" : null, Instant.now(), Instant.now());
            when(repository.findModel("conn_a", id)).thenReturn(Optional.of(row));
            assertThatThrownBy(() -> service.resolveRuntime("conn_a", id)).isInstanceOf(BusinessException.class);
        }
        assertThatThrownBy(() -> service.resolveRuntime("conn_a", "deleted")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(cryptoUtils);
    }

    @Test
    void unknownAndExplicitChatModelsAreNotClassifiedByName() {
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "embed-chat")).thenReturn(Optional.of(model(1, "conn_a", "embed-chat", null, null)));
        when(repository.findModel("conn_a", "bge-chat")).thenReturn(Optional.of(model(2, "conn_a", "bge-chat", null, "{\"chat\":true}")));
        assertThat(service.resolveRuntime("conn_a", "embed-chat").capabilities().chat()).isNull();
        assertThat(service.resolveRuntime("conn_a", "bge-chat").capabilities().chat()).isTrue();
    }

    @Test
    void onlyAnAbsentRegistryPermitsLegacyDefaultResolution() {
        when(systemConfigRepository.findByConfigKey(ProviderConnectionService.DEFAULT_CHAT_KEY)).thenReturn(Optional.empty());
        assertThat(service.chatCatalog().legacyDiscovery()).isTrue();
        assertThat(service.resolveRuntime(null, null)).isNull();
        String marker = ProviderConnectionService.MIGRATION_MARKER;
        when(systemConfigRepository.findByConfigKey(marker)).thenReturn(Optional.of(config(marker, "1")));
        assertThat(service.chatCatalog().legacyDiscovery()).isFalse();
        assertThatThrownBy(() -> service.resolveRuntime("default", null))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("CHAT_MODEL_UNAVAILABLE"));
        verifyNoInteractions(cryptoUtils);
    }

    @Test
    void pickerOnlyReturnsChatOptionsAndNeverExposesConnectionSettings() throws Exception {
        when(repository.listConnections(false)).thenReturn(List.of(connection("conn_a", "A", 1, true),
                connection("conn_b", "B", 1, false), connection("conn_c", "C", 1, true)));
        when(repository.modelsForConnections(List.of("conn_a", "conn_c"))).thenReturn(List.of(
                model(1, "conn_a", "unsupported", null, "{\"chat\":false}"),
                model(2, "conn_c", "embed-chat", 4096, "{\"maxTools\":0}")));
        var catalog = service.chatCatalog();
        assertThat(catalog.legacyDiscovery()).isFalse();
        assertThat(catalog.groups()).containsExactly(new ProviderConnectionService.ChatGroup("conn_c", "C", List.of(
                new ProviderConnectionService.ChatOption("embed-chat", "embed-chat", new ModelCapabilities(0, 4096, null, null, null, null)))));
        assertThat(new ObjectMapper().writeValueAsString(catalog)).doesNotContain("cipher", "baseUrl", "paramsJson", "capabilitiesJson");
        verifyNoInteractions(cryptoUtils, discovery);
    }

    @Test
    void disabledRegistryIsAnAuthoritativeEmptyCatalog() {
        when(repository.listConnections(false)).thenReturn(List.of(connection("conn_a", "A", 1, false)));
        assertThat(service.chatCatalog()).isEqualTo(new ProviderConnectionService.ChatCatalog(false, List.of(), null, false));
        verify(repository, org.mockito.Mockito.never()).modelsForConnections(any());
    }

    @Test
    void incompatibleCatalogCannotFallThroughToLegacyCredentialsWithOrWithoutAStoredDefault() {
        var connection = connection("conn_a", "A", 1, true);
        var disabled = model(1, "conn_a", "model-a", null, "{\"chat\":false}");
        when(repository.listConnections(false)).thenReturn(List.of(connection));
        when(repository.modelsForConnections(List.of("conn_a"))).thenReturn(List.of(disabled));
        assertThatThrownBy(() -> service.resolveRuntime(null, null))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("CHAT_MODEL_UNAVAILABLE"));
        String key = ProviderConnectionService.DEFAULT_CHAT_KEY;
        when(systemConfigRepository.findByConfigKey(key)).thenReturn(Optional.of(config(key, "conn_a|model-a")));
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection));
        when(repository.findModel("conn_a", "model-a")).thenReturn(Optional.of(disabled));
        assertThatThrownBy(() -> service.resolveRuntime("default", "model-a"))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo("CHAT_MODEL_UNAVAILABLE"));
        verifyNoInteractions(cryptoUtils);
    }

    @Test
    void runtimeFallsBackToTheFirstUsableModelWhenNoDefaultIsConfigured() {
        when(systemConfigRepository.findByConfigKey("ai.model-defaults.chat")).thenReturn(Optional.empty());
        when(repository.listConnections(false)).thenReturn(List.of(connection("conn_a", "A", 1, true)));
        when(repository.modelsForConnections(List.of("conn_a"))).thenReturn(List.of(model(1, "conn_a", "model-a", null, null)));
        when(repository.findConnection("conn_a")).thenReturn(Optional.of(connection("conn_a", "A", 1, true)));
        when(repository.findModel("conn_a", "model-a"))
                .thenReturn(Optional.of(model(1, "conn_a", "model-a", null, null)));
        when(cryptoUtils.decrypt("cipher-a")).thenReturn("key-a");

        var runtime = service.resolveRuntime(null, null);

        assertThat(runtime).isNotNull();
        assertThat(runtime.connectionId()).isEqualTo("conn_a");
        assertThat(runtime.modelId()).isEqualTo("model-a");
    }

    private ProviderConnectionRepository.ConnectionRow connection(String id, String name, long revision, boolean enabled) {
        return new ProviderConnectionRepository.ConnectionRow(id, name, null, "OPENAI_CHAT_COMPATIBLE", "API_KEY",
                "https://" + name.toLowerCase() + ".example/v1", "cipher-" + name.toLowerCase(), enabled, null,
                revision, "SUCCESS", null, Instant.now(), 9L, Instant.now(), Instant.now());
    }

    private ProviderConnectionRepository.ModelRow model(long id, String connectionId, String modelId,
                                                         Integer context, String params) {
        return new ProviderConnectionRepository.ModelRow(id, connectionId, modelId, modelId, "PROVIDER",
                true, false, null, context, null, params, Instant.now(), Instant.now());
    }

    private SystemConfig config(String key, String value) {
        SystemConfig config = new SystemConfig();
        config.setConfigKey(key);
        config.setConfigValue(value);
        return config;
    }
}
