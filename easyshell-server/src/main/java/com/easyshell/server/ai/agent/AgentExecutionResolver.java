package com.easyshell.server.ai.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Resolves workspace settings once, before an execution (or background submission) starts. */
@Component
@RequiredArgsConstructor
public class AgentExecutionResolver {
    private final AgentDefinitionSettingsService settings;

    public AgentDefinitionCatalog.Slot primary(String key) {
        return settings.resolve(key == null || key.isBlank() || "default".equals(key)
                ? settings.defaultAgentKey() : key);
    }

    public AgentDefinition delegation(String key) {
        if (key == null || !AgentDefinitionCatalog.KEYS.contains(key)) return null;
        var slot = settings.resolve(key);
        if (!key.equals(slot.key()) || !slot.canBeSubagent()) return null;
        var snapshot = new AgentDefinition();
        snapshot.setName(slot.key());
        snapshot.setDisplayName(slot.displayName());
        snapshot.setSystemPrompt(slot.systemPrompt());
        snapshot.setShippedRole(slot.shippedRole());
        snapshot.setModelProvider(slot.modelProvider());
        snapshot.setModelName(slot.modelName());
        snapshot.setMode("subagent");
        snapshot.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        return snapshot;
    }
}
