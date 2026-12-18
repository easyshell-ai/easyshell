package com.easyshell.server.ai.model.dto;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Typed H-3 policy stored in ai_scheduled_task.security_policy_json. H-3B reads the nested
 * {@code notifications} object (or the earlier {@code notifyPolicy} alias) for severity routing;
 * no second plan store is introduced.
 */
public record AiSecurityScanPolicy(String objective, String scope, ChatExecutionMode executionMode,
                                   String provider, String model, String reasoningEffort, JsonNode notifyPolicy) {

    private static final int MAX_OBJECTIVE = 2000;
    private static final int MAX_SCOPE = 2000;
    private static final int MAX_PROVIDER = 32;
    private static final int MAX_MODEL = 256;
    private static final int MAX_POLICY_JSON = 32_000;
    private static final int MAX_NOTIFY_POLICY_JSON = 16_000;

    public static AiSecurityScanPolicy parse(ObjectMapper mapper, String json) {
        if (json != null && json.length() > MAX_POLICY_JSON) {
            throw new BusinessException(400, "securityPolicyJson is too large");
        }
        JsonNode root;
        try {
            root = json == null || json.isBlank() ? null : mapper.readTree(json);
        } catch (Exception invalid) {
            throw new BusinessException(400, "securityPolicyJson is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new BusinessException(400, "securityPolicyJson must be a JSON object");
        }
        String objective = required(root, "objective", MAX_OBJECTIVE);
        String scope = optional(root, "scope", MAX_SCOPE);
        String mode = optional(root, "executionMode", 16);
        ChatExecutionMode executionMode;
        try {
            executionMode = mode == null ? ChatExecutionMode.BUILD
                    : ChatExecutionMode.valueOf(mode.toUpperCase(Locale.ROOT));
        } catch (RuntimeException invalid) {
            throw new BusinessException(400, "Unsupported security executionMode: " + mode);
        }
        JsonNode notify = root.get("notifyPolicy");
        if (notify == null) notify = root.get("severityNotifyPolicy");
        if (notify != null && !notify.isNull() && !notify.isObject()) {
            throw new BusinessException(400, "notifyPolicy must be a JSON object");
        }
        if (notify != null && notify.toString().length() > MAX_NOTIFY_POLICY_JSON) {
            throw new BusinessException(400, "notifyPolicy is too large");
        }
        return new AiSecurityScanPolicy(objective, scope, executionMode,
                optional(root, "provider", MAX_PROVIDER),
                optional(root, "model", MAX_MODEL),
                AiModelSelection.effort(optional(root, "reasoningEffort", 16)),
                notify);
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("schemaVersion", 1);
        snapshot.put("objective", objective);
        snapshot.put("scope", scope);
        snapshot.put("executionMode", executionMode.name());
        snapshot.put("provider", provider);
        snapshot.put("model", model);
        snapshot.put("reasoningEffort", reasoningEffort);
        snapshot.put("notifyPolicy", notifyPolicy);
        return snapshot;
    }

    public String message() {
        return scope == null || scope.isBlank() ? objective : objective + "\n\nScope: " + scope;
    }

    private static String required(JsonNode root, String field, int max) {
        String value = optional(root, field, max);
        if (value == null) throw new BusinessException(400, "securityPolicyJson." + field + " is required");
        return value;
    }

    private static String optional(JsonNode root, String field, int max) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) throw new BusinessException(400, field + " must be a string");
        String value = node.asText().trim();
        if (value.isEmpty()) return null;
        if (value.length() > max) throw new BusinessException(400, field + " is too long");
        return value;
    }
}
