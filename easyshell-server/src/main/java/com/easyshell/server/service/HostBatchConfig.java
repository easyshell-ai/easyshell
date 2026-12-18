package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** One read stage's global defaults plus the sparse overrides selected for that stage. */
final class HostBatchConfig {
    private final ObjectMapper json;
    private final Map<String, String> defaults;

    HostBatchConfig(ObjectMapper json, AgentConfigService config) {
        this.json = json;
        // The override key is NOT NULL, so this uses the domain's global fallback and validation.
        this.defaults = config.desiredValues(null);
    }

    Map<String, Object> view(String stored) {
        var desired = desired(stored);
        var result = new LinkedHashMap<String, Object>();
        result.put("heartbeatInterval", Integer.parseInt(desired.get(AgentConfigService.KEY_HEARTBEAT)));
        result.put("logLevel", desired.get(AgentConfigService.KEY_LOG_LEVEL));
        return result;
    }

    Map<String, String> desired(String stored) {
        if (stored == null || stored.isBlank()) return defaults;
        Map<String, Object> edits;
        try {
            edits = json.readValue(stored, new TypeReference<>() { });
        } catch (Exception invalid) {
            return defaults;
        }
        if (edits == null) return defaults;
        var desired = new TreeMap<>(defaults);
        for (String key : AgentConfigService.EDITABLE) {
            Object value = edits.get(key);
            if (value == null) continue;
            try {
                var normalized = AgentConfigService.normalizeEdits(Map.of(key, value));
                desired.put("heartbeatInterval".equals(key) ? AgentConfigService.KEY_HEARTBEAT
                        : AgentConfigService.KEY_LOG_LEVEL, normalized.get(key).toString());
            } catch (BusinessException invalid) {
                // desiredValues ignores out-of-range overrides but rejects malformed values.
                if (!"HEARTBEAT_INTERVAL_OUT_OF_RANGE".equals(invalid.getMessage())
                        && !"LOG_LEVEL_INVALID".equals(invalid.getMessage())) throw invalid;
            }
        }
        return desired;
    }
}
