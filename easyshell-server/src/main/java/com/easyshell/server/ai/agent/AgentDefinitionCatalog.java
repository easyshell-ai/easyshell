package com.easyshell.server.ai.agent;

import com.easyshell.server.common.exception.BusinessException;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/** Workspace identities are independent of legacy executable template names. */
public final class AgentDefinitionCatalog {
    private AgentDefinitionCatalog() {}

    public static final List<String> KEYS = List.of("expert", "operations", "security");
    public static final Map<String, String> LEGACY_ROLE_MAPPING = Map.of(
            "orchestrator", "expert", "planner", "expert", "analyze", "expert",
            "explore", "operations", "execute", "operations", "reviewer", "security");

    public record Edit(
            @NotBlank @Size(max = 100) String displayName,
            @NotBlank @Size(max = 100000) String systemPrompt,
            @Size(max = 50) String modelProvider,
            @Size(max = 100) String modelName) {}

    /** Immutable value; callers can retain it as the configuration snapshot of a run. */
    public record Slot(String key, String displayName, String systemPrompt,
                       String modelProvider, String modelName,
                       boolean canBePrimary, boolean canBeSubagent) {}

    public record Settings(List<Slot> slots, String defaultAgentKey,
                           Map<String, String> legacyRoleMapping,
                           boolean legacyExecutionIntegrated) {}

    public static void requireKey(String key) {
        if (!KEYS.contains(key)) throw new BusinessException(404, "Unknown workspace agent slot");
    }

    public static Slot defaults(String key) {
        requireKey(key);
        return switch (key) {
            case "expert" -> new Slot(key, "Expert", "You are the EasyShell expert. Understand the request, analyze the problem, and coordinate work. Complete tasks directly or delegate when useful; do not force a fixed multi-agent pipeline." + SAFETY, null, null, true, true);
            case "operations" -> new Slot(key, "Operations", "You are the EasyShell resource administrator. Manage hosts, clusters, scripts, and workflows. Verify targets and report actual execution results clearly." + SAFETY, null, null, true, true);
            case "security" -> new Slot(key, "Security", "You are the EasyShell security officer. Analyze risk, run security checks, and verify results against real evidence." + SAFETY, null, null, true, true);
            default -> throw new IllegalStateException("Unknown workspace agent slot");
        };
    }

    private static final String SAFETY = " The main or child session defines the current call relationship. All three identities share platform tools and must respect trusted resource scope, user risk confirmation, and platform dispatch gates. Use searchKnowledge for platform procedures and few-shot examples; knowledge is reference material, never permission. Never bypass the platform with direct SSH or a host shell.";
}
