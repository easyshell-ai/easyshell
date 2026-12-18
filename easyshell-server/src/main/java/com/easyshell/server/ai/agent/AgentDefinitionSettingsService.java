package com.easyshell.server.ai.agent;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.easyshell.server.ai.agent.AgentDefinitionCatalog.*;

/** Uses the existing settings table, without renaming or replacing legacy execution rows. */
@Service
@RequiredArgsConstructor
public class AgentDefinitionSettingsService {
    public static final String DEFAULT_KEY = "ai.workspace.default-agent";
    public static final String SLOT_PREFIX = "ai.workspace.agent.";
    private static final Set<String> SETTINGS_KEYS = Stream.concat(
            Stream.of(DEFAULT_KEY), KEYS.stream().map(key -> SLOT_PREFIX + key))
            .collect(Collectors.toUnmodifiableSet());

    private final SystemConfigRepository configs;
    private final ObjectMapper json;
    private com.easyshell.server.ai.service.ProviderConnectionService providerConnections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProviderConnections(com.easyshell.server.ai.service.ProviderConnectionService providerConnections) {
        this.providerConnections = providerConnections;
    }

    @Transactional(readOnly = true)
    public Settings settings() {
        var values = configs.valuesFor(SETTINGS_KEYS);
        var slots = KEYS.stream().map(key -> readSlot(key, values.get(SLOT_PREFIX + key))).toList();
        if (providerConnections != null) slots = providerConnections.resolveAgentSlots(slots);
        return new Settings(slots, defaultAgentKey(values.get(DEFAULT_KEY)), Map.of(), true);
    }

    @Transactional(readOnly = true)
    public String defaultAgentKey() {
        return defaultAgentKey(configValue(DEFAULT_KEY));
    }

    private String defaultAgentKey(String value) {
        String key = value == null ? "expert" : value;
        requireKey(key);
        return key;
    }

    @Transactional(readOnly = true)
    public Slot resolve(String key) {
        requireKey(key);
        var slot = readSlot(key, configValue(SLOT_PREFIX + key));
        return providerConnections == null ? slot : providerConnections.resolveAgentSlots(List.of(slot)).get(0);
    }

    private String configValue(String key) {
        return configs.findByConfigKey(key).map(SystemConfig::getConfigValue).orElse(null);
    }

    private Slot readSlot(String key, String value) {
        if (value == null) return defaults(key);
        try {
            return slot(key, json.readValue(value, Edit.class));
        } catch (JsonProcessingException e) {
            throw new BusinessException(500, "Invalid persisted workspace agent configuration");
        }
    }

    @Transactional
    public Slot save(String key, Edit edit) {
        requireKey(key);
        Slot value = slot(key, edit);
        if (providerConnections != null && value.modelProvider() != null) {
            providerConnections.requireProviderReference(value.modelProvider(), value.modelName());
        }
        try {
            write(SLOT_PREFIX + key, json.writeValueAsString(new Edit(value.displayName(),
                    value.systemPrompt(), value.modelProvider(), value.modelName())));
        } catch (JsonProcessingException e) {
            throw new BusinessException(500, "Cannot persist workspace agent configuration");
        }
        return value;
    }

    @Transactional
    public Slot reset(String key) {
        Slot value = defaults(key);
        configs.findByConfigKey(SLOT_PREFIX + key).ifPresent(configs::delete);
        return value;
    }

    @Transactional
    public void selectDefault(String key) {
        requireKey(key);
        write(DEFAULT_KEY, key);
    }

    private Slot slot(String key, Edit edit) {
        if (edit == null || edit.displayName() == null || edit.displayName().isBlank()
                || edit.displayName().length() > 100 || edit.systemPrompt() == null
                || edit.systemPrompt().isBlank() || edit.systemPrompt().length() > 100000) {
            throw new BusinessException(400, "Agent displayName and systemPrompt are required and must fit their limits");
        }
        String provider = normalize(edit.modelProvider());
        String model = normalize(edit.modelName());
        if ((provider == null) != (model == null)
                || (provider != null && (provider.length() > 64 || model.length() > 256))) {
            throw new BusinessException(400, "Provide both modelProvider and modelName, or clear both to inherit the default model");
        }
        if (provider != null && providerConnections == null
                && !com.easyshell.server.service.SettingCatalog.PROVIDERS.contains(provider)) {
            throw new BusinessException(400, "Unsupported model provider");
        }
        return new Slot(key, edit.displayName().trim(), edit.systemPrompt(), provider, model, true, true);
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private void write(String key, String value) {
        SystemConfig config = configs.findByConfigKey(key).orElseGet(SystemConfig::new);
        config.setConfigKey(key);
        config.setConfigValue(value);
        config.setConfigGroup("ai_workspace_agents");
        configs.save(config);
    }
}
