package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.model.dto.AgentDefinitionRequest;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.tool.*;
import com.easyshell.server.ai.agent.DelegateTaskTool;
import com.easyshell.server.ai.agent.GetTaskResultTool;
import com.easyshell.server.common.result.R;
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

    private static final Set<String> BUILT_IN_AGENTS = Set.of(
            "orchestrator", "explore", "execute", "analyze", "planner", "reviewer"
    );

    private final AgentDefinitionRepository agentDefinitionRepository;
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
    private final SubAgentTool subAgentTool;
    private final DelegateTaskTool delegateTaskTool;
    private final GetTaskResultTool getTaskResultTool;
    private final ChatModelFactory chatModelFactory;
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
        String[] knownProviders = {"openai", "anthropic", "gemini", "ollama"};
        List<Map<String, Object>> result = new ArrayList<>();
        for (String prov : knownProviders) {
            boolean configured = isProviderConfigured(prov);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", prov);
            m.put("configured", configured);
            m.put("model", chatModelFactory.getConfigValue("ai." + prov + ".model", ""));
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

    private boolean isProviderConfigured(String provider) {
        String apiKey = chatModelFactory.getConfigValue("ai." + provider + ".api-key", "");
        if (!apiKey.isBlank()) return true;
        if ("ollama".equals(provider)) {
            String baseUrl = chatModelFactory.getConfigValue("ai." + provider + ".base-url", "");
            return !baseUrl.isBlank();
        }
        return false;
    }

    @GetMapping
    public R<List<AgentDefinition>> listAll() {
        requireLegacyCrud();
        return R.ok(agentDefinitionRepository.findAllByOrderByIdAsc());
    }

    @GetMapping("/{id}")
    public R<AgentDefinition> getById(@PathVariable Long id) {
        requireLegacyCrud();
        return agentDefinitionRepository.findById(id)
                .map(R::ok)
                .orElse(R.fail(404, "Agent not found"));
    }

    @PostMapping
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> create(@Valid @RequestBody AgentDefinitionRequest request) {
        requireLegacyCrud();
        if (agentDefinitionRepository.existsByName(request.getName())) {
            return R.fail("Agent name already exists: " + request.getName());
        }

        AgentDefinition agent = new AgentDefinition();
        agent.setName(request.getName());
        agent.setDisplayName(request.getDisplayName());
        agent.setMode(request.getMode());
        agent.setPermissions(request.getPermissions());
        agent.setModelProvider(request.getModelProvider());
        agent.setModelName(request.getModelName());
        agent.setSystemPrompt(request.getSystemPrompt());
        agent.setEnabled(request.getEnabled() != null ? request.getEnabled() : true);
        agent.setDescription(request.getDescription());

        AgentDefinition saved = agentDefinitionRepository.save(agent);
        auditChange("CREATE_AI_AGENT",saved.getId());
        invalidateAfterCommit();
        return R.ok(saved);
    }

    @PutMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> update(@PathVariable Long id, @Valid @RequestBody AgentDefinitionRequest request) {
        requireLegacyCrud();
        return agentDefinitionRepository.findById(id)
                .map(agent -> {
                    agent.setDisplayName(request.getDisplayName());
                    agent.setMode(request.getMode());
                    agent.setPermissions(request.getPermissions());
                    agent.setModelProvider(request.getModelProvider());
                    agent.setModelName(request.getModelName());
                    agent.setSystemPrompt(request.getSystemPrompt());
                    if (request.getEnabled() != null) agent.setEnabled(request.getEnabled());
                    agent.setDescription(request.getDescription());
                    AgentDefinition saved = agentDefinitionRepository.save(agent);
                    auditChange("UPDATE_AI_AGENT",id);
                    invalidateAfterCommit();
                    return R.ok(saved);
                })
                .orElse(R.fail(404, "Agent not found"));
    }

    @PatchMapping("/{id}/toggle")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<AgentDefinition> toggle(@PathVariable Long id) {
        requireLegacyCrud();
        return agentDefinitionRepository.findById(id)
                .map(agent -> {
                    agent.setEnabled(!agent.getEnabled());
                    AgentDefinition saved = agentDefinitionRepository.save(agent);
                    auditChange("TOGGLE_AI_AGENT",id);
                    invalidateAfterCommit();
                    return R.ok(saved);
                })
                .orElse(R.fail(404, "Agent not found"));
    }

    @DeleteMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    @PreAuthorize("hasRole('USER')")
    public R<Void> delete(@PathVariable Long id) {
        requireLegacyCrud();
        return agentDefinitionRepository.findById(id)
                .map(agent -> {
                    if (BUILT_IN_AGENTS.contains(agent.getName())) {
                        return R.<Void>fail("Cannot delete built-in agent: " + agent.getName());
                    }
                    agentDefinitionRepository.deleteById(id);
                    auditChange("DELETE_AI_AGENT",id);
                    invalidateAfterCommit();
                    return R.<Void>ok();
                })
                .orElse(R.fail(404, "Agent not found"));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment = new org.springframework.core.env.StandardEnvironment();

    /** All deployments edit only the three settings slots; migration profiles grant no CRUD capability. */
    private void requireLegacyCrud() {
        throw new com.easyshell.server.common.exception.BusinessException(409,
                "LEGACY_AGENT_CRUD_RETIRED_USE_DEFAULT_SLOTS");
    }

    private void auditChange(String action,Long id) {
        var auth=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        var actor=users.requireActive(auth);
        audit.logSync(actor.getId(),actor.getUsername(),action,"ai_agent",String.valueOf(id),null,null,"success");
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
