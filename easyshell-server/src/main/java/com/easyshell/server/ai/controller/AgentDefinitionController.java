package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.model.dto.AgentDefinitionRequest;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.*;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.agent.GetTaskResultTool;
import com.easyshell.server.common.result.R;
import com.easyshell.server.repository.SystemConfigRepository;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/agents")
@RequiredArgsConstructor
public class AgentDefinitionController {
    private static final List<String> LEGACY_PROVIDERS = List.of("openai", "anthropic", "gemini", "ollama");

    private final HostListTool hostListTool;
    private final HostTagTool hostTagTool;
    private final ScriptExecuteTool scriptExecuteTool;
    private final SoftwareDetectTool softwareDetectTool;
    private final TaskManageTool taskManageTool;
    private final ScriptManageTool scriptManageTool;
    private final ClusterManageTool clusterManageTool;
    private final MonitoringTool monitoringTool;
    private final AuditQueryTool auditQueryTool;
    private final ScheduledTaskTool scheduledTaskTool;
    private final DelegateTaskTool delegateTaskTool;
    private final GetTaskResultTool getTaskResultTool;
    private final ChatModelFactory chatModelFactory;
    private final SystemConfigRepository configs;
    private final com.easyshell.server.ai.agent.AgentDefinitionSettingsService agentSettings;
    private final com.easyshell.server.ai.service.ProviderConnectionService providerConnections;

    @GetMapping("/defaults")
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.ai.agent.AgentDefinitionCatalog.Settings> defaults() {
        users.requireActive(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        return R.ok(agentSettings.settings());
    }

    @PutMapping("/defaults/{key}")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.ai.agent.AgentDefinitionCatalog.Slot> saveDefault(
            @PathVariable String key,
            @Valid @RequestBody com.easyshell.server.ai.agent.AgentDefinitionCatalog.Edit request) {
        var saved = agentSettings.save(key, request);
        auditSlotChange("UPDATE_AI_AGENT", key);
        invalidateAfterCommit();
        return R.ok(saved);
    }

    @PostMapping("/defaults/{key}/reset")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<com.easyshell.server.ai.agent.AgentDefinitionCatalog.Slot> resetDefault(@PathVariable String key) {
        var saved = agentSettings.reset(key);
        auditSlotChange("RESET_AI_AGENT", key);
        invalidateAfterCommit();
        return R.ok(saved);
    }

    @PutMapping("/default-selection")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> selectDefault(@Valid @RequestBody DefaultSelection request) {
        agentSettings.selectDefault(request.key());
        auditSlotChange("SELECT_DEFAULT_AI_AGENT", request.key());
        return R.ok();
    }

    public record DefaultSelection(@jakarta.validation.constraints.NotBlank String key) {}

    private void auditSlotChange(String action, String key) {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        var actor = users.requireActive(auth);
        audit.logSync(actor.getId(), actor.getUsername(), action, "ai_agent_slot", key, null, null, "success");
    }

    @GetMapping("/available-tools")
    public R<List<Map<String, String>>> getAvailableTools() {
        Object[] tools = {
                hostListTool, hostTagTool, scriptExecuteTool, softwareDetectTool,
                taskManageTool, scriptManageTool, clusterManageTool,
                monitoringTool, auditQueryTool, scheduledTaskTool,
                delegateTaskTool, getTaskResultTool
        };
        ToolCallback[] callbacks = ToolCallbacks.from(tools);
        List<Map<String, String>> result = Arrays.stream(callbacks)
                .map(cb -> {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("name", cb.getToolDefinition().name());
                    m.put("description", cb.getToolDefinition().description());
                    return m;
                })
                .collect(Collectors.toList());
        return R.ok(result);
    }

    @GetMapping("/available-providers")
    public R<List<Map<String, Object>>> getAvailableProviders() {
        var keys = new HashSet<String>();
        for (String provider : LEGACY_PROVIDERS) {
            keys.add("ai." + provider + ".api-key");
            keys.add("ai." + provider + ".model");
        }
        keys.add("ai.ollama.base-url");
        var settings = configs.valuesFor(keys);
        List<Map<String, Object>> result = new ArrayList<>();
        for (String prov : LEGACY_PROVIDERS) {
            boolean configured = !settings.getOrDefault("ai." + prov + ".api-key", "").isBlank()
                    || "ollama".equals(prov) && !settings.getOrDefault("ai.ollama.base-url", "").isBlank();
            String model = settings.getOrDefault("ai." + prov + ".model", "");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", prov);
            m.put("configured", configured);
            m.put("model", model.isBlank() ? "" : model);
            result.add(m);
        }
        for (var catalog : providerConnections.catalog()) {
            var connection = catalog.connection();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", connection.id());
            m.put("label", connection.displayName());
            m.put("configured", true);
            m.put("model", catalog.models().stream().filter(model -> !Boolean.FALSE.equals(model.capabilities().chat()))
                    .map(model -> model.modelId()).findFirst().orElse(""));
            result.add(m);
        }
        return R.ok(result);
    }

    @GetMapping
    public R<List<AgentDefinition>> listAll() {
        throw retiredCrud();
    }

    @GetMapping("/{id}")
    public R<AgentDefinition> getById(@PathVariable Long id) {
        throw retiredCrud();
    }

    @PostMapping
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> create(@Valid @RequestBody AgentDefinitionRequest request) {
        throw retiredCrud();
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> update(@PathVariable Long id, @Valid @RequestBody AgentDefinitionRequest request) {
        throw retiredCrud();
    }

    @PatchMapping("/{id}/toggle")
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> toggle(@PathVariable Long id) {
        throw retiredCrud();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('USER')")
    public R<Void> delete(@PathVariable Long id) {
        throw retiredCrud();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;

    /** All deployments edit only the three settings slots; migration profiles grant no CRUD capability. */
    private static com.easyshell.server.common.exception.BusinessException retiredCrud() {
        return new com.easyshell.server.common.exception.BusinessException(409,
                "LEGACY_AGENT_CRUD_RETIRED_USE_DEFAULT_SLOTS");
    }

    private void invalidateAfterCommit() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { chatModelFactory.invalidateCache(); }
                    });
        } else chatModelFactory.invalidateCache();
    }
}
