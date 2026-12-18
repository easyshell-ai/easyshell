package com.easyshell.server.ai.agent;

import com.easyshell.server.ai.chat.BuiltinPrompt;
import com.easyshell.server.common.exception.BusinessException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/** Workspace identities are independent of legacy executable template names. */
public final class AgentDefinitionCatalog {
    private AgentDefinitionCatalog() {}

    public static final List<String> KEYS = List.of("expert", "operations", "security");

    public record Edit(
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(max = 100000) String systemPrompt,
            @Size(max = 50) String modelProvider,
            @Size(max = 100) String modelName) {}

    /** Immutable value; callers can retain it as the configuration snapshot of a run. */
    public record Slot(String key, String displayName, String systemPrompt,
                        String modelProvider, String modelName,
                       boolean canBePrimary, boolean canBeSubagent,
                       @com.fasterxml.jackson.annotation.JsonIgnore BuiltinPrompt shippedRole) {
        public Slot(String key, String displayName, String systemPrompt, String modelProvider, String modelName,
                    boolean canBePrimary, boolean canBeSubagent) {
            this(key, displayName, systemPrompt, modelProvider, modelName, canBePrimary, canBeSubagent, null);
        }
    }

    public record Settings(List<Slot> slots, String defaultAgentKey,
                           Map<String, String> legacyRoleMapping,
                           boolean legacyExecutionIntegrated) {}

    public static void requireKey(String key) {
        if (!KEYS.contains(key)) throw new BusinessException(404, "Unknown workspace agent slot");
    }

    public static Slot defaults(String key) {
        requireKey(key);
        return switch (key) {
            case "expert" -> defaultSlot(key, "Expert", BuiltinPrompt.EXPERT);
            case "operations" -> defaultSlot(key, "Operations", BuiltinPrompt.OPERATIONS);
            case "security" -> defaultSlot(key, "Security", BuiltinPrompt.SECURITY);
            default -> throw new IllegalStateException("Unknown workspace agent slot");
        };
    }

    private static Slot defaultSlot(String key, String displayName, BuiltinPrompt role) {
        String prompt = role.content() + " " + BuiltinPrompt.AGENT_SAFETY.content();
        return new Slot(key, displayName, prompt, null, null, true, true, role);
    }
}
