package com.easyshell.server.config;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.repository.ScriptRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class DataInitializerTest {
    @Test
    void restartPreservesExistingConfigAndDisabledBuiltinAgent() {
        var state = mock(SetupStateRepository.class);
        var users = mock(UserRepository.class);
        var scripts = mock(ScriptRepository.class);
        var configs = mock(SystemConfigRepository.class);
        var agents = mock(AgentDefinitionRepository.class);
        var passwords = mock(PasswordEncoder.class);
        var configRecords = new HashMap<String, SystemConfig>();
        var agentRecords = new HashMap<String, AgentDefinition>();
        when(users.existsByUsername(anyString())).thenReturn(true);
        when(scripts.existsByName(anyString())).thenReturn(true);
        when(configs.findByConfigKey(anyString())).thenAnswer(call ->
                Optional.ofNullable(configRecords.get(call.getArgument(0))));
        when(configs.save(any(SystemConfig.class))).thenAnswer(call -> {
            SystemConfig config = call.getArgument(0);
            configRecords.put(config.getConfigKey(), config);
            return config;
        });
        when(agents.findByName(anyString())).thenAnswer(call ->
                Optional.ofNullable(agentRecords.get(call.getArgument(0))));
        when(agents.save(any(AgentDefinition.class))).thenAnswer(call -> {
            AgentDefinition agent = call.getArgument(0);
            agentRecords.put(agent.getName(), agent);
            return agent;
        });
        var initializer = new DataInitializer(scripts, configs, agents, state);

        initializer.initialize();
        SystemConfig config = configRecords.get("ai.enabled");
        AgentDefinition agent = agentRecords.get("explore");
        assertEquals("config.desc.ai_enabled", config.getDescription());
        assertEquals("false", config.getConfigValue());
        assertTrue(agent.getEnabled());
        assertEquals(100, agentRecords.get("orchestrator").getMaxIterations());
        assertEquals("100", configRecords.get("ai.orchestrator.max-iterations").getConfigValue());
        assertEquals("100", configRecords.get("ai.orchestrator.max-tool-calls").getConfigValue());
        agentRecords.get("orchestrator").setMaxIterations(25);
        var resourceTemplates = List.of(
                agentRecords.get(ResourceAgentService.HOST_TEMPLATE_KEY),
                agentRecords.get(ResourceAgentService.CLUSTER_TEMPLATE_KEY));
        for (AgentDefinition template : resourceTemplates) {
            assertTrue(template.getEnabled());
            assertEquals("[]", template.getPermissions());
            assertEquals("subagent", template.getMode());
            assertNull(template.getModelProvider());
            assertNull(template.getModelName());
            template.setEnabled(false);
            template.setDisplayName("custom resource name");
            template.setPermissions("[{\"tool\":\"*\",\"action\":\"deny\"}]");
            template.setModelProvider("custom-provider");
            template.setModelName("custom-model");
            template.setSystemPrompt("custom resource prompt");
            template.setMaxIterations(2);
            template.setDescription("custom resource description");
        }
        config.setDescription("自定义描述");
        config.setConfigValue("custom value");
        config.setConfigGroup("custom group");
        agent.setEnabled(false);
        agent.setDescription("自定义 agent");
        clearInvocations(configs, agents);

        initializer.initialize();

        assertEquals("自定义描述", config.getDescription());
        assertEquals("custom value", config.getConfigValue());
        assertEquals("custom group", config.getConfigGroup());
        assertFalse(agent.getEnabled());
        assertEquals("自定义 agent", agent.getDescription());
        assertEquals(25, agentRecords.get("orchestrator").getMaxIterations());
        for (AgentDefinition template : resourceTemplates) {
            assertFalse(template.getEnabled());
            assertEquals("custom resource name", template.getDisplayName());
            assertEquals("[{\"tool\":\"*\",\"action\":\"deny\"}]", template.getPermissions());
            assertEquals("custom-provider", template.getModelProvider());
            assertEquals("custom-model", template.getModelName());
            assertEquals("custom resource prompt", template.getSystemPrompt());
            assertEquals(2, template.getMaxIterations());
            assertEquals("custom resource description", template.getDescription());
        }
        verify(configs, never()).save(any(SystemConfig.class));
        verify(agents, never()).save(any(AgentDefinition.class));
        verifyNoInteractions(users, passwords);
        verify(state, times(2)).lock();
    }

    @Test
    void unavailableIdentityStatePreventsDefaultWrites() {
            var state = mock(SetupStateRepository.class);
            var users = mock(UserRepository.class);
            var scripts = mock(ScriptRepository.class);
            var configs = mock(SystemConfigRepository.class);
            var agents = mock(AgentDefinitionRepository.class);
            var passwords = mock(PasswordEncoder.class);
            when(state.lock()).thenThrow(new DataAccessResourceFailureException("missing state"));
            var initializer = new DataInitializer(scripts, configs, agents, state);

            assertThrows(RuntimeException.class, initializer::initialize);
            verifyNoInteractions(users, scripts, configs, agents, passwords);
    }
}
