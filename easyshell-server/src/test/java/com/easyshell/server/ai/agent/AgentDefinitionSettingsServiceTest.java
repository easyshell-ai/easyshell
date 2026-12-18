package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.ai.service.ModelOutboundPolicy;
import com.easyshell.server.ai.service.ProviderConnectionRepository;
import com.easyshell.server.ai.service.ProviderConnectionService;
import com.easyshell.server.ai.service.ProviderModelDiscoveryService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.ai.agent.AgentDefinitionSettingsService.DEFAULT_KEY;
import static com.easyshell.server.ai.agent.AgentDefinitionSettingsService.SLOT_PREFIX;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AgentDefinitionSettingsServiceTest {
    @Test void settingsReadsOneFreshBatchAndChecksConfiguredProvider() {
        var repository = mock(SystemConfigRepository.class);
        var providers = mock(ProviderConnectionService.class);
        when(providers.resolveAgentSlots(anyList())).thenAnswer(call -> call.getArgument(0));
        var service = new AgentDefinitionSettingsService(repository, new ObjectMapper());
        service.setProviderConnections(providers);
        var keys = Set.of(DEFAULT_KEY, SLOT_PREFIX + "expert", SLOT_PREFIX + "operations", SLOT_PREFIX + "security");
        when(repository.valuesFor(keys)).thenReturn(Map.of(DEFAULT_KEY, "security", SLOT_PREFIX + "operations", """
                {"displayName":" Operator ","systemPrompt":" duties ","modelProvider":" conn_ops ","modelName":" v1 "}
                """)).thenReturn(Map.of());

        var configured = service.settings();
        assertThat(configured.defaultAgentKey()).isEqualTo("security");
        assertThat(configured.slots()).containsExactly(AgentDefinitionCatalog.defaults("expert"),
                new AgentDefinitionCatalog.Slot("operations", "Operator", " duties ", "conn_ops", "v1", true, true),
                AgentDefinitionCatalog.defaults("security"));
        verify(providers).resolveAgentSlots(configured.slots());

        var reset = service.settings();
        assertThat(reset.defaultAgentKey()).isEqualTo("expert");
        assertThat(reset.slots()).contains(AgentDefinitionCatalog.defaults("operations"));
        verify(repository, times(2)).valuesFor(keys);
        verifyNoMoreInteractions(repository);
    }

    @Test void catalogCollationAliasesAreProtectedButCannotBeSaved() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
        db.execute("ALTER TABLE ai_provider_connection ALTER COLUMN id VARCHAR_IGNORECASE(64) NOT NULL");
        db.execute("ALTER TABLE ai_provider_model ALTER COLUMN connection_id VARCHAR_IGNORECASE(64) NOT NULL");
        db.execute("ALTER TABLE ai_provider_model ALTER COLUMN model_id VARCHAR_IGNORECASE(256) NOT NULL");
        exerciseCatalogAliases(db);
    }

    static void exerciseCatalogAliases(JdbcTemplate db) throws Exception {
        var catalog = spy(new ProviderConnectionRepository(db));
        var configs = mock(SystemConfigRepository.class);
        var json = new ObjectMapper();
        var discovery = mock(ProviderModelDiscoveryService.class);
        var providers = new ProviderConnectionService(catalog, discovery, configs,
                mock(CryptoUtils.class), json, mock(ModelOutboundPolicy.class));
        var settings = new AgentDefinitionSettingsService(configs, json);
        settings.setProviderConnections(providers);
        catalog.insertConnection("conn_a", "A", null, "OLLAMA", "NONE", null, null, 1L);
        long selected = catalog.addModel("conn_a", "chat", "Chat", "MANUAL", true, null, null, null, null);
        long other = catalog.addModel("conn_a", "chat-v2", "Other", "MANUAL", true, null, null, null, null);
        catalog.insertConnection("conn_b", "B", null, "OLLAMA", "NONE", null, null, 1L);
        catalog.addModel("conn_b", "chat-v2", "Other", "MANUAL", true, null, null, null, null);
        var alias = new AgentDefinitionCatalog.Edit("A", "duties", "conn_A", "CHAT");
        var stored = new SystemConfig();
        stored.setConfigKey(SLOT_PREFIX + "expert");
        stored.setConfigValue(json.writeValueAsString(alias));
        when(configs.findByConfigKey(stored.getConfigKey())).thenReturn(Optional.of(stored));
        when(configs.valuesFor(anySet())).thenReturn(Map.of(stored.getConfigKey(), stored.getConfigValue(),
                SLOT_PREFIX + "operations", json.writeValueAsString(
                        new AgentDefinitionCatalog.Edit("B", "duties", "conn_B", "CHAT-V2"))));

        var slots = settings.settings().slots();
        verify(catalog).bindings(anyList());
        verify(catalog, never()).findConnection(anyString());
        verify(catalog, never()).findModel(anyString(), anyString());
        assertThat(slots.get(0)).isEqualTo(new AgentDefinitionCatalog.Slot("expert", "A", "duties", "conn_a", "chat", true, true));
        assertThat(slots.get(1)).isEqualTo(new AgentDefinitionCatalog.Slot("operations", "B", "duties", "conn_b", "chat-v2", true, true));
        assertThat(settings.resolve("expert")).isEqualTo(slots.get(0));
        for (var invalid : List.of(alias, new AgentDefinitionCatalog.Edit("A", "duties", "conn_A", "chat"),
                new AgentDefinitionCatalog.Edit("A", "duties", "conn_a", "CHAT"))) {
            assertThatThrownBy(() -> settings.save("expert", invalid)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo("NONCANONICAL_AGENT_MODEL"));
        }
        verify(configs, never()).save(any());
        assertThatThrownBy(() -> providers.archive("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
        assertThatThrownBy(() -> providers.deleteModel("conn_a", selected)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
        providers.deleteModel("conn_a", other);
        assertThat(catalog.findModelById(other)).isEmpty();
        assertThat(catalog.findModelById(selected)).isPresent();
        assertThat(catalog.findConnection("conn_a").orElseThrow().archivedAt()).isNull();
        settings.save("expert", new AgentDefinitionCatalog.Edit("A", "duties", "conn_a", "chat"));
        verify(configs).save(stored);

        // Simulate an older discovery write and a canonical agent selection before any refresh.
        when(configs.valuesFor(anySet())).thenReturn(Map.of(stored.getConfigKey(), stored.getConfigValue()));
        db.update("UPDATE ai_provider_model SET connection_id='conn_A',source='PROVIDER' WHERE id=?", selected);
        assertThat(db.queryForObject("SELECT connection_id FROM ai_provider_model WHERE id=?", String.class, selected))
                .isEqualTo("conn_A");
        for (String owner : List.of("conn_a", "conn_A")) {
            assertThatThrownBy(() -> providers.deleteModel(owner, selected)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
            assertThatThrownBy(() -> providers.archive(owner, 1)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
            assertThat(providers.models(owner, false)).singleElement().satisfies(row -> {
                assertThat(row.connectionId()).isEqualTo("conn_a");
                assertThat(row.id()).isEqualTo(selected);
            });
        }
        assertThat(providers.chatCatalog().groups()).filteredOn(group -> group.provider().equals("conn_a"))
                .singleElement().satisfies(group -> assertThat(group.models()).extracting(ProviderConnectionService.ChatOption::model)
                        .containsExactly("chat"));
        var patch = new ProviderConnectionService.PatchModel(null, "Operator", 4096, null, null);
        assertThatThrownBy(() -> providers.patchModel("conn_B", selected, patch)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> providers.deleteModel("conn_B", selected)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(404));
        assertThat(providers.patchModel("conn_a", selected, patch).connectionId()).isEqualTo("conn_a");
        when(discovery.discover(any())).thenReturn(List.of(new ProviderModelDiscoveryService.DiscoveredModel("chat", "Chat"),
                new ProviderModelDiscoveryService.DiscoveredModel("new", "New")));
        assertThat(providers.syncModels("conn_A", 1L)).extracting(ProviderConnectionService.ModelView::connectionId)
                .containsExactly("conn_a", "conn_a");
        assertThat(db.queryForList("SELECT connection_id FROM ai_provider_model WHERE connection_id=?", String.class, "conn_a"))
                .containsExactly("conn_a", "conn_a");
        assertThat(catalog.findModelById(selected).orElseThrow().contextWindow()).isEqualTo(4096);
        assertThatThrownBy(() -> providers.deleteModel("conn_A", selected)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_AGENT"));
        providers.deleteModel("conn_A", catalog.findModel("conn_a", "new").orElseThrow().id());
        assertThat(catalog.findModel("conn_a", "new")).isEmpty();

        when(configs.valuesFor(anySet())).thenReturn(Map.of());
        exerciseDefaultAliases(providers, configs, selected);
        exercisePlanAliases(db, providers, selected);
        exerciseWorkflowScalars(db, catalog, providers);
        assertThat(catalog.findModelById(selected)).isPresent();
        assertThat(catalog.findConnection("conn_a").orElseThrow().archivedAt()).isNull();
    }

    private static void exerciseDefaultAliases(ProviderConnectionService providers, SystemConfigRepository configs,
                                               long selected) {
        var chat = new SystemConfig();
        var embedding = new SystemConfig();
        when(configs.findByConfigKey(ProviderConnectionService.DEFAULT_CHAT_KEY)).thenReturn(Optional.of(chat));
        when(configs.findByConfigKey(ProviderConnectionService.DEFAULT_EMBEDDING_KEY)).thenReturn(Optional.of(embedding));
        for (var setting : List.of(chat, embedding)) {
            setting.setConfigValue("conn_A|CHAT");
            assertThat(assertThrows(BusinessException.class, () -> providers.archive("conn_a", 1)).getCode()).isEqualTo(409);
            assertThat(assertThrows(BusinessException.class, () -> providers.deleteModel("conn_A", selected)).getCode())
                    .isEqualTo(409);
            setting.setConfigValue("");
        }
        providers.setModelDefaults("conn_A|CHAT", "conn_A|CHAT");
        assertThat(chat.getConfigValue()).isEqualTo("conn_a|chat");
        assertThat(embedding.getConfigValue()).isEqualTo("conn_a|chat");
        for (var runtime : List.of(providers.resolveRuntime("conn_A", "CHAT"),
                providers.resolveEmbeddingRuntime("conn_A", "CHAT"))) {
            assertThat(runtime.connectionId()).isEqualTo("conn_a");
            assertThat(runtime.modelId()).isEqualTo("chat");
        }
        assertThat(assertThrows(BusinessException.class, () -> providers.archive("conn_A", 1)).getCode()).isEqualTo(409);
        providers.setModelDefaults("", "");
    }

    private static void exerciseWorkflowScalars(JdbcTemplate db, ProviderConnectionRepository catalog,
                                                ProviderConnectionService providers) {
        db.update("""
                INSERT INTO workflow_version(workflow_id,version,definition_json,definition_sha256)
                VALUES(102,1,'{"nodes":[
                    {"type":"llm","config":{"provider":"conn_a","model":123}},
                    {"type":"llm","config":{"provider":"conn_A","model":456.0}},
                    {"type":"classifier","config":{"provider":"conn_A","model":true}}
                ]}','scalars')
                """);
        for (String model : List.of("123", "456", "true")) {
            long id = catalog.addModel("conn_a", model, model, "MANUAL", true, null, null, null, null);
            assertThatThrownBy(() -> providers.deleteModel("conn_a", id)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_WORKFLOW"));
            assertThat(catalog.findModelById(id)).isPresent();
        }
        long unrelated = catalog.addModel("conn_a", "456.0", "Decimal", "MANUAL", true, null, null, null, null);
        providers.deleteModel("conn_a", unrelated);
        assertThat(catalog.findModelById(unrelated)).isEmpty();
    }

    private static void exercisePlanAliases(JdbcTemplate db, ProviderConnectionService providers, long selected) {
        db.update("""
                INSERT INTO workflow_version(workflow_id,version,definition_json,definition_sha256)
                VALUES(101,1,'{"nodes":[{"type":"llm","config":{"provider":"conn_A","model":"CHAT"}}]}','alias')
                """);
        assertThatThrownBy(() -> providers.archive("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_WORKFLOW"));
        assertThatThrownBy(() -> providers.deleteModel("conn_A", selected)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_WORKFLOW"));
        db.update("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled)
                VALUES(1,1,'Alias','{"provider":"conn_A","model":"CHAT"}',FALSE)
                """);
        assertThatThrownBy(() -> providers.archive("conn_a", 1)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_PLAN"));
        assertThatThrownBy(() -> providers.deleteModel("conn_A", selected)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_PLAN"));
        db.update("""
                INSERT INTO ai_scheduled_task(name,task_type,target_type,target_ids,cron_expression,enabled,ai_provider,ai_model)
                VALUES('Alias','custom','agent','node','0 0 * * * *',FALSE,'conn_B','CHAT-V2')
                """);
        long scheduled = db.queryForObject("SELECT id FROM ai_provider_model WHERE connection_id='conn_b'", Long.class);
        assertThatThrownBy(() -> providers.deleteModel("conn_b", scheduled)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("MODEL_IN_USE_BY_PLAN"));
    }

    @Test void invalidPersistedValuesFailEquallyForBatchAndScalarReads() {
        var repository = mock(SystemConfigRepository.class);
        var service = new AgentDefinitionSettingsService(repository, new ObjectMapper());
        String key = SLOT_PREFIX + "expert";
        var config = new SystemConfig();
        when(repository.findByConfigKey(key)).thenReturn(Optional.of(config));
        String partialModel = """
                {"displayName":"A","systemPrompt":"B","modelProvider":"openai"}
                """;
        Map.of("{", 500, "null", 400, partialModel, 400).forEach((value, code) -> {
            config.setConfigValue(value);
            when(repository.valuesFor(anySet())).thenReturn(Map.of(key, value));
            assertThat(assertThrows(BusinessException.class, service::settings).getCode()).isEqualTo(code);
            assertThat(assertThrows(BusinessException.class, () -> service.resolve("expert")).getCode()).isEqualTo(code);
        });
        when(repository.valuesFor(anySet())).thenReturn(Map.of(DEFAULT_KEY, "unknown"));
        assertThat(assertThrows(BusinessException.class, service::settings).getCode()).isEqualTo(404);
    }

    @Test void editsSelectionAndResetSurviveNewServiceAndPersistenceContext() {
        var config = new Configuration().addAnnotatedClass(SystemConfig.class);
        config.setProperties(properties());
        try (var factory = config.buildSessionFactory()) {
            var em = SharedEntityManagerCreator.createSharedEntityManager(factory);
            var fragments = org.springframework.data.repository.core.support.RepositoryComposition.RepositoryFragments.just(
                    new com.easyshell.server.repository.SettingValuesImpl(em));
            var repository = new JpaRepositoryFactory(em).getRepository(SystemConfigRepository.class, fragments);
            var transactions = new TransactionTemplate(new JpaTransactionManager(factory));
            var service = new AgentDefinitionSettingsService(repository, new ObjectMapper());
            transactions.executeWithoutResult(status -> {
                var defaults = service.settings();
                assertThat(defaults.slots()).extracting(AgentDefinitionCatalog.Slot::key)
                        .containsExactly("expert", "operations", "security");
                String safety = " " + BuiltinPrompt.AGENT_SAFETY.content();
                assertThat(defaults.slots()).extracting(AgentDefinitionCatalog.Slot::systemPrompt)
                        .containsExactly(BuiltinPrompt.EXPERT.content() + safety,
                                BuiltinPrompt.OPERATIONS.content() + safety, BuiltinPrompt.SECURITY.content() + safety);
                assertThat(defaults.legacyExecutionIntegrated()).isTrue();
                assertThat(defaults.legacyRoleMapping()).isEmpty();
                assertThat(defaults.slots()).allSatisfy(slot -> {
                    assertThat(slot.canBePrimary()).isTrue();
                    assertThat(slot.canBeSubagent()).isTrue();
                });
                service.save("operations", new AgentDefinitionCatalog.Edit("My operator", "custom duties", "openai", "test-model"));
                service.selectDefault("security");
                for (String key : java.util.List.of("ai.prompt.base", "ai.prompt.task.archived",
                        "ai.orchestrator.system-prompt-override", "ai.prompt.unrelated")) {
                    var setting = new SystemConfig();
                    setting.setConfigKey(key);
                    setting.setConfigValue("saved");
                    repository.save(setting);
                }
            });
            var restarted = new AgentDefinitionSettingsService(repository, new ObjectMapper());
            transactions.executeWithoutResult(status -> {
                assertThat(repository.savedPromptSettings()).extracting(SystemConfig::getConfigKey)
                        .containsExactly("ai.orchestrator.system-prompt-override", "ai.prompt.base", "ai.prompt.task.archived");
                var saved = restarted.resolve("operations");
                assertThat(saved.displayName()).isEqualTo("My operator");
                assertThat(saved.systemPrompt()).isEqualTo("custom duties");
                assertThat(saved.modelProvider()).isEqualTo("openai");
                assertThat(saved.modelName()).isEqualTo("test-model");
                assertThat(saved.canBePrimary()).isTrue();
                assertThat(saved.canBeSubagent()).isTrue();
                assertThat(restarted.defaultAgentKey()).isEqualTo("security");
                var settings = restarted.settings();
                assertThat(settings.defaultAgentKey()).isEqualTo("security");
                assertThat(settings.slots()).contains(saved);
                restarted.reset("operations");
            });
            transactions.executeWithoutResult(status -> {
                assertThat(service.resolve("operations")).isEqualTo(AgentDefinitionCatalog.defaults("operations"));
                assertThat(service.defaultAgentKey()).isEqualTo("security");
            });
            transactions.executeWithoutResult(status -> {
                service.save("expert", new AgentDefinitionCatalog.Edit("rollback", "rollback", null, null));
                status.setRollbackOnly();
            });
            transactions.executeWithoutResult(status ->
                    assertThat(service.resolve("expert")).isEqualTo(AgentDefinitionCatalog.defaults("expert")));
        }
    }

    @Test void onlyWorkspaceSlotsAreValidAndConfigurationDoesNotExposeIterationLimits() throws Exception {
        assertThat(AgentDefinitionCatalog.KEYS).containsExactly("expert", "operations", "security");
        for (var role : java.util.List.of("orchestrator", "planner", "analyze", "explore", "execute", "reviewer")) {
            assertThatThrownBy(() -> AgentDefinitionCatalog.requireKey(role)).isInstanceOf(BusinessException.class);
        }
        var json = new ObjectMapper();
        assertThat(json.writeValueAsString(AgentDefinitionCatalog.defaults("expert"))).doesNotContain("\"maxIterations\":", "\"mode\":", "\"permissions\":");
        assertThat(json.writeValueAsString(new AgentDefinition())).doesNotContain("maxIterations");
        var request = json.readValue("{\"maxIterations\":999}", com.easyshell.server.ai.model.dto.AgentDefinitionRequest.class);
        assertThat(request.getMaxIterations()).isEqualTo(5);
    }

    @Test void rejectsExtraSlotsAndPartialModelSelection() {
        var service = new AgentDefinitionSettingsService(mock(SystemConfigRepository.class), new ObjectMapper());
        assertThatThrownBy(() -> service.selectDefault("orchestrator")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.resolve("custom")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.save("expert", new AgentDefinitionCatalog.Edit("name", "prompt", "openai", null)))
                .isInstanceOf(BusinessException.class);
    }

    private java.util.Properties properties() {
        var properties = new java.util.Properties();
        properties.setProperty("hibernate.connection.url", "jdbc:h2:mem:agent-settings-" + UUID.randomUUID());
        properties.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        properties.setProperty("hibernate.hbm2ddl.auto", "create-drop");
        properties.setProperty("hibernate.show_sql", "false");
        return properties;
    }
}
