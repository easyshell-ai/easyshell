package com.easyshell.server.ai.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Resolves workspace settings once, before an execution (or background submission) starts. */
@Component
@RequiredArgsConstructor
public class AgentExecutionResolver {
    private final AgentDefinitionSettingsService settings;
    private boolean finalWorkspace;

    @org.springframework.beans.factory.annotation.Autowired
    public void setEnvironment(org.springframework.core.env.Environment environment) {
        finalWorkspace = environment.acceptsProfiles(org.springframework.core.env.Profiles.of("workspace-final"));
    }

    public AgentDefinitionCatalog.Slot primary(String key) {
        return settings.resolve(key == null || key.isBlank() || "default".equals(key)
                ? settings.defaultAgentKey() : key);
    }

    public boolean allowsLegacyDefinitions() { return false; }

    public AgentDefinition delegation(String name, AgentDefinition legacy) {
        if (name == null || !AgentDefinitionCatalog.KEYS.contains(name)
                && !AgentDefinitionCatalog.LEGACY_ROLE_MAPPING.containsKey(name)) return null;
        String key = AgentDefinitionCatalog.KEYS.contains(name) ? name
                : AgentDefinitionCatalog.LEGACY_ROLE_MAPPING.get(name);
        if (key == null) return null;
        if (legacy instanceof Snapshot) return key.equals(legacy.getName()) ? legacy : null;
        var slot = settings.resolve(key);
        Snapshot snapshot = new Snapshot();
        snapshot.setName(slot.key());
        snapshot.setDisplayName(slot.displayName());
        snapshot.setSystemPrompt(slot.systemPrompt());
        snapshot.setModelProvider(slot.modelProvider());
        snapshot.setModelName(slot.modelName());
        snapshot.setMode("subagent");
        snapshot.setPermissions("[{\"tool\":\"*\",\"action\":\"allow\"}]");
        return snapshot;
    }

    private static final class Snapshot extends AgentDefinition {}
}
