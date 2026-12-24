package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinitionSettingsService;
import com.easyshell.server.ai.agent.AgentDefinitionCatalog;
import com.easyshell.server.ai.controller.AgentDefinitionController;
import com.easyshell.server.ai.controller.AiConfigController;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.util.CryptoUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class AiSettingsBatchTest extends MigratedH2TestSupport {
    @Autowired JdbcTemplate db;
    @Autowired EntityManagerFactory factory;
    @Autowired SystemConfigRepository settings;
    private final ObjectMapper json = new ObjectMapper();
    private Statistics stats;
    private ProviderConnectionRepository catalog;
    private ProviderConnectionService connections;
    private AiConfigController config;
    private AgentDefinitionController agents;
    private AgentDefinitionSettingsService slots;

    @BeforeEach void initialize() {
        stats = factory.unwrap(SessionFactory.class).getStatistics();
        catalog = spy(new ProviderConnectionRepository(db));
        connections = new ProviderConnectionService(catalog, mock(ProviderModelDiscoveryService.class), settings,
                mock(CryptoUtils.class), json, mock(ModelOutboundPolicy.class));
        slots = new AgentDefinitionSettingsService(settings, json);
        agents = new AgentDefinitionController(null, null, null, null, null, null, null, null, null, null,
                null, null, null, settings, slots, connections);
        config = new AiConfigController(settings, null, null, null, null, json, null, null, null, connections, null);
        db.update("DELETE FROM ai_provider_model");
        db.update("DELETE FROM ai_provider_connection");
        db.update("DELETE FROM system_config WHERE config_key LIKE 'ai.%'");
    }

    @Test void eachReadTakesOneFreshSettingsProjectionEvenWithUnrelatedRows() throws Exception {
        db.update("""
                INSERT INTO system_config(config_key,config_value)
                SELECT CONCAT('ai.prompt.task.old-',x),'unrelated' FROM SYSTEM_RANGE(1,1000)
                """);
        db.update("""
                INSERT INTO system_config(config_key,config_value) VALUES
                  ('ai.openai.api-key','opaque-fixture'),('ai.openai.model','sample'),
                  ('ai.ollama.base-url','local-fixture'),('ai.github-copilot.oauth-token','opaque-fixture'),
                  ('ai.workspace.default-agent','operations'),('ai.memory.embedding-provider','ollama')
                """);
        for (boolean configured : List.of(true, false)) {
            stats.clear();
            var form = config.getConfig().getData();
            assertThat(form.getProviders().get("openai").getApiKey()).isEqualTo(configured ? "***" : "");
            assertThat(json.writeValueAsString(form)).doesNotContain("opaque-fixture", "unrelated");
            assertBatch(1);
            var available = agents.getAvailableProviders().getData();
            assertThat(available).extracting(row -> row.get("key")).containsExactly("openai", "anthropic", "gemini", "ollama");
            assertThat(available.get(0)).containsEntry("configured", configured).containsEntry("model", "sample");
            assertThat(available.get(3)).containsEntry("configured", true);
            assertThat(json.writeValueAsString(available)).doesNotContain("opaque-fixture", "local-fixture");
            assertBatch(1);
            assertThat(slots.settings().defaultAgentKey()).isEqualTo("operations");
            assertBatch(1);
            var ready = config.readiness().getData();
            assertThat(ready).containsEntry("chatReady", configured).containsEntry("embeddingReady", true)
                    .containsEntry("sopReady", configured);
            assertThat(json.writeValueAsString(ready)).doesNotContain("opaque-fixture", "local-fixture");
            // Runtime independently checks chat and embedding defaults and the migration marker.
            assertThat(stats.getPrepareStatementCount()).isEqualTo(4);
            db.update("UPDATE system_config SET config_value=' ' WHERE config_key='ai.openai.api-key'");
        }
    }

    private void assertBatch(int count) {
        assertThat(stats.getPrepareStatementCount()).isEqualTo(count);
        assertThat(stats.getEntityLoadCount()).isZero();
        stats.clear();
    }

    @Test void caseInsensitiveColumnReturnsTheSameSlotAndSwitchAsScalarRuntimeReads() {
        db.execute("ALTER TABLE system_config ALTER COLUMN config_key VARCHAR_IGNORECASE(128) NOT NULL");
        db.update("INSERT INTO system_config(config_key,config_value) VALUES('AI.ENABLED','false'),('AI.WORKSPACE.AGENT.EXPERT',?)",
                "{\"displayName\":\"old\",\"systemPrompt\":\"stored\"}");
        assertThat(config.getConfig().getData().isEnabled()).isFalse();
        assertThat(config.readiness().getData()).containsEntry("aiEnabled", false);
        assertThat(settings.findByConfigKey("ai.enabled").orElseThrow().getConfigValue()).isEqualTo("false");
        assertThat(slots.settings().slots().get(0)).isEqualTo(slots.resolve("expert"));
        assertThat(slots.resolve("expert").systemPrompt()).isEqualTo("stored");
        var updated = slots.save("expert", new AgentDefinitionCatalog.Edit("new", "changed", null, null));
        settings.flush();
        assertThat(slots.settings().slots().get(0)).isEqualTo(updated);
        assertThat(slots.resolve("expert")).isEqualTo(updated);
    }

    @Test void seededEmbeddingSettingsDoNotCreateAnOrphanOrSurfaceAnOldPhantomDefault() {
        db.update("""
                INSERT INTO system_config(config_key,config_value) VALUES
                  ('ai.default.provider','openai'),('ai.memory.embedding-provider','openai'),
                  ('ai.memory.embedding-model','text-embedding-3-small')
                """);
        assertThat(connections.migrateLegacyOnce(null)).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_provider_model", Integer.class)).isZero();
        assertThat(settings.findByConfigKey(ProviderConnectionService.DEFAULT_EMBEDDING_KEY)).isEmpty();
        db.update("INSERT INTO system_config(config_key,config_value) VALUES (?,?)",
                ProviderConnectionService.DEFAULT_EMBEDDING_KEY, "conn_legacy_openai|text-embedding-3-small");
        assertThat(connections.modelDefaults()).isEqualTo(new ProviderConnectionService.ModelDefault("", "", ""));
        assertThat(connections.resolveEmbeddingRuntime(null, null)).isNull();
    }

    @Test void automaticSelectionMatchesRuntimeUntilAnOperatorPinsOrClearsAModel() {
        catalog.insertConnection("conn_a", "Gateway", "custom", "OLLAMA", "NONE", "http://localhost", null, null);
        for (String id : List.of("z", "a")) catalog.addModel("conn_a", id, id, "MANUAL", true, null, null, null, null);
        assertThat(connections.modelDefaults()).isEqualTo(new ProviderConnectionService.ModelDefault("", "", "conn_a|a"));
        assertThat(connections.chatCatalog().automatic()).isTrue();
        assertThat(connections.chatCatalog().systemDefault().modelId()).isEqualTo(connections.resolveRuntime("default", null).modelId());
        assertThat(settings.findByConfigKey(ProviderConnectionService.DEFAULT_CHAT_KEY)).isEmpty();
        assertThat(connections.setModelDefaults("conn_a|z", null).automaticChat()).isEmpty();
        assertThat(connections.chatCatalog().automatic()).isFalse();
        assertThat(connections.chatCatalog().systemDefault().modelId()).isEqualTo("z");
        assertThat(connections.setModelDefaults("", null).automaticChat()).isEqualTo("conn_a|a");
    }

    @Test void oneModelBatchSelectsTheFirstEligibleConnectionWithoutRevivingDisabledOrArchivedEntries() {
        for (int i = 0; i < 100; i++) {
            String id = "conn_" + (100 + i);
            catalog.insertConnection(id, id, "custom", "OLLAMA", "NONE", "http://localhost", null, null);
            catalog.addModel(id, "test", "test", "MANUAL", true, null, null, null, null);
        }
        db.update("UPDATE ai_provider_connection SET enabled=FALSE WHERE id='conn_101'");
        db.update("UPDATE ai_provider_connection SET archived_at=NOW() WHERE id='conn_102'");
        db.update("UPDATE ai_provider_model SET missing=TRUE WHERE connection_id='conn_103'");
        db.update("UPDATE ai_provider_model SET params_json=? WHERE connection_id='conn_104'", "{\"chat\":false}");
        db.update("UPDATE ai_provider_model SET enabled=FALSE WHERE connection_id BETWEEN 'conn_105' AND 'conn_198'");
        for (String id : List.of("conn_100", "conn_199")) {
            clearInvocations(catalog);
            assertThat(connections.resolveRuntime(null, null).connectionId()).isEqualTo(id);
            verify(catalog).modelsForConnections(anyList());
            verify(catalog, never()).listModels(anyString(), anyBoolean());
            db.update("UPDATE ai_provider_model SET enabled=FALSE WHERE connection_id=?", id);
        }
        clearInvocations(catalog);
        assertThatThrownBy(() -> connections.resolveRuntime(null, null)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("CHAT_MODEL_UNAVAILABLE"));
        verify(catalog).modelsForConnections(anyList());
        verify(catalog, never()).listModels(anyString(), anyBoolean());
        assertThat(connections.chatCatalog()).isEqualTo(new ProviderConnectionService.ChatCatalog(false, List.of(), null, false));
    }
}
