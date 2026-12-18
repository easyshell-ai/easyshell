package com.easyshell.server.config;

import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SetupStateRepository;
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
    void initializationKeepsOnlyThreeEditableSlotsSeparateFromInternalResourceTemplates() {
        var configs = mock(SystemConfigRepository.class);
        var agents = mock(AgentDefinitionRepository.class);
        var records = new HashMap<String, AgentDefinition>();
        var edits = new HashMap<String, SystemConfig>();
        var custom = new SystemConfig();
        custom.setConfigKey("ai.workspace.agent.expert");
        custom.setConfigValue("{\"displayName\":\"自定义专家\",\"systemPrompt\":\"保留用户提示词\"}");
        edits.put(custom.getConfigKey(), custom);
        when(configs.findByConfigKey(anyString())).thenAnswer(call -> Optional.ofNullable(edits.get(call.getArgument(0))));
        when(configs.save(any(SystemConfig.class))).thenAnswer(call -> {
            SystemConfig row = call.getArgument(0); edits.put(row.getConfigKey(), row); return row;
        });
        when(agents.findByName(anyString())).thenAnswer(call -> Optional.ofNullable(records.get(call.getArgument(0))));
        when(agents.save(any(AgentDefinition.class))).thenAnswer(call -> {
            AgentDefinition row = call.getArgument(0); records.put(row.getName(), row); return row;
        });
        var initializer = new DataInitializer(configs, agents, mock(SetupStateRepository.class));

        initializer.initialize();

        assertEquals(java.util.Set.of(ResourceAgentService.HOST_TEMPLATE_KEY, ResourceAgentService.CLUSTER_TEMPLATE_KEY), records.keySet());
        var settings = new com.easyshell.server.ai.agent.AgentDefinitionSettingsService(configs, new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals(List.of("expert", "operations", "security"), settings.settings().slots().stream().map(s -> s.key()).toList());
        assertEquals("自定义专家", settings.resolve("expert").displayName());
        assertEquals("保留用户提示词", settings.resolve("expert").systemPrompt());
        var host = records.get(ResourceAgentService.HOST_TEMPLATE_KEY);
        host.setSystemPrompt("用户已有资源模板"); host.setEnabled(false);
        clearInvocations(agents, configs);

        initializer.initialize();

        assertEquals("用户已有资源模板", host.getSystemPrompt());
        assertFalse(host.getEnabled());
        verify(agents, never()).save(any());
        verify(configs, never()).save(any());
        for (String legacy : List.of("orchestrator", "explore", "execute", "analyze", "planner", "reviewer")) {
            verify(agents, never()).findByName(legacy);
        }
    }

    @Test
    void restartPreservesExistingConfigAndDisabledInternalResourceTemplates() {
        var state = mock(SetupStateRepository.class);
        var users = mock(UserRepository.class);
        var configs = mock(SystemConfigRepository.class);
        var agents = mock(AgentDefinitionRepository.class);
        var passwords = mock(PasswordEncoder.class);
        var configRecords = new HashMap<String, SystemConfig>();
        var agentRecords = new HashMap<String, AgentDefinition>();
        when(users.existsByUsername(anyString())).thenReturn(true);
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
        var initializer = new DataInitializer(configs, agents, state);

        initializer.initialize();
        SystemConfig config = configRecords.get("ai.enabled");
        assertEquals("config.desc.ai_enabled", config.getDescription());
        assertEquals("true", config.getConfigValue());
        assertEquals(java.util.Set.of(ResourceAgentService.HOST_TEMPLATE_KEY,
                ResourceAgentService.CLUSTER_TEMPLATE_KEY), agentRecords.keySet());
        for (String legacy : List.of("orchestrator", "explore", "execute", "analyze", "planner", "reviewer")) {
            verify(agents, never()).findByName(legacy);
        }
        assertFalse(configRecords.containsKey("ai.orchestrator.max-iterations"));
        assertFalse(configRecords.containsKey("ai.orchestrator.max-tool-calls"));
        assertFalse(configRecords.containsKey("ai.quota.daily-limit"));
        assertFalse(configRecords.containsKey("ai.quota.max-tokens"));
        for (String prefix : List.of("ai.planning.", "ai.plan.", "ai.review.", "ai.dag.", "ai.adaptive.")) {
            assertFalse(configRecords.keySet().stream().anyMatch(key -> key.startsWith(prefix)), prefix);
        }
        assertFalse(configRecords.containsKey("ai.orchestrator.max-consecutive-errors"));
        assertFalse(configRecords.containsKey("ai.channel.discord.guild-id"));
        assertFalse(configRecords.containsKey("ai.channel.context-mode"));
        assertFalse(configRecords.containsKey("ai.channel.telegram.model"));
        assertEquals("true", configRecords.get("ai.iteration.persistence.enabled").getConfigValue());
        assertEquals("true", configRecords.get("ai.sop.enabled").getConfigValue());
        assertFalse(configRecords.containsKey("ai.sop.extraction-cron"));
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
        clearInvocations(configs, agents);

        initializer.initialize();

        assertEquals("自定义描述", config.getDescription());
        assertEquals("custom value", config.getConfigValue());
        assertEquals("custom group", config.getConfigGroup());
        assertEquals(java.util.Set.of(ResourceAgentService.HOST_TEMPLATE_KEY,
                ResourceAgentService.CLUSTER_TEMPLATE_KEY), agentRecords.keySet());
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
        for (String legacy : List.of("orchestrator", "explore", "execute", "analyze", "planner", "reviewer")) {
            verify(agents, never()).findByName(legacy);
        }
        verifyNoInteractions(users, passwords);
        verify(state, times(2)).lock();
    }

    @Test
    void unavailableIdentityStatePreventsDefaultWrites() {
            var state = mock(SetupStateRepository.class);
            var users = mock(UserRepository.class);
            var configs = mock(SystemConfigRepository.class);
            var agents = mock(AgentDefinitionRepository.class);
            var passwords = mock(PasswordEncoder.class);
            when(state.lock()).thenThrow(new DataAccessResourceFailureException("missing state"));
            var initializer = new DataInitializer(configs, agents, state);

            assertThrows(RuntimeException.class, initializer::initialize);
            verifyNoInteractions(users, configs, agents, passwords);
    }
}
