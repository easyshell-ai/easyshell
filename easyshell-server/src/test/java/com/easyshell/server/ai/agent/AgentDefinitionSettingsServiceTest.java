package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class AgentDefinitionSettingsServiceTest {
    @Test void editsSelectionAndResetSurviveNewServiceAndPersistenceContext() {
        var config = new Configuration().addAnnotatedClass(SystemConfig.class);
        config.setProperties(properties());
        try (var factory = config.buildSessionFactory()) {
            var em = SharedEntityManagerCreator.createSharedEntityManager(factory);
            var repository = new JpaRepositoryFactory(em).getRepository(SystemConfigRepository.class);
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
        var service = new AgentDefinitionSettingsService(org.mockito.Mockito.mock(SystemConfigRepository.class), new ObjectMapper());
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
