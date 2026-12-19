package com.easyshell.server.ai.service;

import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.context.AiMessageContextService;
import com.easyshell.server.ai.context.ModelHistory;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatSegmentVO;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Internal producer only. User admission must continue rejecting delegated children. */
@Service
@RequiredArgsConstructor
public class AiDelegatedSessionWriter {
    private final AiChatSessionRepository sessions;
    private final AiChatMessageRepository messages;
    private final LiteUserAccess users;
    private final ObjectMapper json;
    private final SensitiveDataFilter filter;
    private final com.easyshell.server.service.AuditLogService audit;
    private final AiSessionWorkspaceService sessionWorkspaces;
    private final com.easyshell.server.ai.resource.ResourceAgentService resources;
    private final HistoryReceipts historyReceipts;
    private ShellInvocationService shellInvocations;
    @org.springframework.beans.factory.annotation.Autowired
    private AiMessageContextService contexts;
    @org.springframework.beans.factory.annotation.Autowired
    private ModelHistory modelHistory;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShellInvocations(ShellInvocationService shellInvocations) { this.shellInvocations = shellInvocations; }

    AiToolContext newChild(AiToolContext parent) {
        return new AiToolContext(parent.userId(), parent.sourceIp(), UUID.randomUUID().toString(),
                parent.scope(), parent.executionMode());
    }

    /** The caller owns the new run snapshot and reserves the child ID before entering admission. */
    @Transactional(propagation = Propagation.MANDATORY)
    AiChatMessage create(AiToolContext parent, String childId, AgentDefinition frozen, String description, String prompt) {
        users.requireActive(parent.userId());
        var source = sessions.findByIdForUpdate(parent.sessionId())
                .orElseThrow(() -> new BusinessException(404, "Parent session not found"));
        AiSessionAccess.requireLegacyWritable(source);
        String binding = requireScope(source, parent, true);
        if (source.getParentSessionId() != null) requireFrozenScope(source, parent);
        var child = new AiChatSession();
        if (sessions.existsById(childId)) throw new IllegalStateException("Delegated session already exists");
        child.setId(childId);
        child.setParentSessionId(source.getId());
        sessionWorkspaces.inheritFromParent(child, source);
        child.setUserId(parent.userId());
        child.setResourceAgentId(binding);
        child.setAgentName(frozen.getName());
        child.setProvider(frozen.getModelProvider());
        String title = description == null || description.isBlank() ? frozen.getName() : description;
        title = filter.filter(title);
        child.setTitle(title.substring(0, Math.min(128, title.length())));
        child.setMessageCount(2);
        sessions.saveAndFlush(child);
        var snapshot = new AiChatMessage();
        snapshot.setSessionId(child.getId());
        snapshot.setRole("system");
        snapshot.setContent(filter.filter(frozen.getSystemPrompt()));
        try {
            var definition = new java.util.LinkedHashMap<String, Object>();
            definition.put("name", frozen.getName());
            definition.put("systemPrompt", frozen.getSystemPrompt());
            definition.put("permissions", frozen.getPermissions());
            definition.put("modelProvider", frozen.getModelProvider());
            definition.put("modelName", frozen.getModelName());
            if (frozen.getReasoningEffort() != null) definition.put("reasoningEffort", frozen.getReasoningEffort());
            definition.put("maxIterations", frozen.getMaxIterations());
            snapshot.setProcessData(json.writeValueAsString(filter.filterJson(json.convertValue(java.util.Map.of(
                    "agentDefinition", definition, "scope", scopeDocument(parent.scope()),
                    "executionMode", parent.executionMode().name()), Object.class))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Cannot freeze delegation", error);
        }
        messages.save(snapshot);
        return appendTask(parent, child, prompt);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    AiChatMessage followUp(AiToolContext parent, AiToolContext target, AgentDefinition agent, String prompt) {
        users.requireActive(parent.userId());
        var source = sessions.findByIdForUpdate(parent.sessionId()).orElseThrow(AiDelegatedSessionWriter::unavailable);
        var child = sessions.findByIdForUpdate(target.sessionId()).orElseThrow(AiDelegatedSessionWriter::unavailable);
        if (!parent.sessionId().equals(source.getId()) || !target.sessionId().equals(child.getId())
                || !source.getId().equals(child.getParentSessionId()) || source.getId().equals(child.getId())
                || !parent.userId().equals(child.getUserId()) || !agent.getName().equals(child.getAgentName())
                || !Objects.equals(source.getWorkspaceClusterId(), child.getWorkspaceClusterId())) throw unavailable();
        AiSessionAccess.requireLegacyWritable(source);
        AiSessionAccess.requireLegacyWritable(child);
        requireScope(source, parent, true);
        if (source.getParentSessionId() != null) requireFrozenScope(source, parent);
        requireScope(child, target, false);
        var original = requireFrozenScope(child, target);
        if (!agent.getName().equals(original.path("name").textValue())
                || !Objects.equals(agent.getPermissions(), original.path("permissions").textValue())) throw unavailable();
        var task = appendTask(parent, child, prompt);
        child.setMessageCount(Math.toIntExact(messages.countBySessionId(child.getId())));
        return task;
    }

    private static ChatAdmissionRejection unavailable() {
        return new ChatAdmissionRejection(409, "Direct child session unavailable");
    }

    /** Only earlier messages of this admitted child may precede the new delegation prompt. */
    @Transactional(readOnly = true)
    public List<Message> history(AiToolContext child, Long taskId) {
        var local = contexts.activeMessages(child.sessionId(), child.userId()).stream()
                .filter(row -> child.sessionId().equals(row.getSessionId())).toList();
        var history = new java.util.ArrayList<Message>();
        var active = ModelHistory.select(modelHistory, local).messages();
        var receipts = historyReceipts.forHistory(child.sessionId(), child.userId(), active);
        for (var row : active) {
            if (taskId.equals(row.getId()) && "user".equals(row.getRole())) return List.copyOf(history);
            var text = filter.filter(Objects.toString(row.getContent(), ""));
            if (text.isBlank()) continue;
            switch (row.getRole()) {
                case "user" -> history.add(UserMessage.builder().text(text)
                        .metadata(Map.of(ContinuationPayload.USER_MESSAGE_ID, row.getId())).build());
                case "assistant" -> history.add(new AssistantMessage(text));
                case AiChatMessage.BACKGROUND -> history.add(AiChatService.reportMessage(row, text));
            }
            if (row.getId() != null) history.addAll(receipts.getOrDefault(row.getId(), List.of()));
        }
        throw unavailable();
    }

    private AiChatMessage appendTask(AiToolContext parent, AiChatSession child, String prompt) {
        var task = new AiChatMessage();
        task.setSessionId(child.getId());
        task.setRole("user");
        task.setContent(filter.filter(prompt));
        task.setProcessData("{\"executionMode\":\"" + parent.executionMode().name() + "\"}");
        messages.save(task);
        audit.logSync(parent.userId(), null, "AI_DELEGATE_START", "ai_chat_session", child.getId(),
                "parentSessionId=" + parent.sessionId(), parent.sourceIp(), "success");
        return task;
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public void requireExecution(AiToolContext context) {
        users.requireActive(context.userId());
        var session = sessions.findById(context.sessionId()).orElseThrow();
        AiSessionAccess.requireLegacyWritable(session);
        if (session.getParentSessionId() == null) {
            throw new BusinessException(409, "Delegated session scope changed");
        }
        requireScope(session, context, false);
        requireFrozenScope(session, context);
    }

    /** A valid full proof alone cannot widen the selection frozen on a delegated session. */
    private com.fasterxml.jackson.databind.JsonNode requireFrozenScope(AiChatSession session, AiToolContext context) {
        var snapshots = messages.findBySessionIdOrderByCreatedAtAsc(session.getId()).stream()
                .filter(message -> "system".equals(message.getRole()) && message.getProcessData() != null)
                .toList();
        if (snapshots.size() != 1) throw new BusinessException(409, "Delegated scope snapshot unavailable");
        try {
            var expected = json.readTree(json.writeValueAsString(filter.filterJson(
                    json.convertValue(scopeDocument(context.scope()), Object.class))));
            var stored = json.readTree(snapshots.get(0).getProcessData());
            if (!stored.has("agentDefinition") || !expected.equals(stored.get("scope"))
                    || !context.executionMode().name().equals(stored.path("executionMode").asText())) {
                throw new ChatAdmissionRejection(409, "Delegated frozen scope changed");
            }
            return stored.get("agentDefinition");
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new BusinessException(409, "Delegated scope snapshot unavailable");
        }
    }

    private java.util.Map<String, Object> scopeDocument(AiToolContext.Scope scope) {
        if (scope instanceof AiToolContext.Hosts hosts) {
            return java.util.Map.of("kind", "HOST_SELECTION", "value", hosts.value());
        }
        if (scope instanceof AiToolContext.Selected selected) {
            return java.util.Map.of("kind", "SELECTED", "value", selected.value());
        }
        if (scope instanceof AiToolContext.Resource resource) {
            return java.util.Map.of("kind", "RESOURCE", "value", resource.value());
        }
        if (scope instanceof AiToolContext.Global) return java.util.Map.of("kind", "GLOBAL");
        throw new BusinessException(409, "Unsupported delegation scope");
    }

    /** Keep legacy binding equality. Only an unbound workspace root can establish a child's
     * binding from a matching, freshly revalidated cluster proof. No scope is re-resolved/adopted. */
    private String requireScope(AiChatSession session, AiToolContext context, boolean creatingChild) {
        if (context.scope() instanceof AiToolContext.Hosts) {
            if (session.getResourceAgentId() != null || session.getWorkspaceClusterId() != null) {
                throw new BusinessException(409, "Delegation scope does not match parent session");
            }
            var proofs = com.easyshell.server.ai.tool.scope.ResourceScopes.parentProofs(context.scope());
            if (!proofs.isEmpty() && !proofs.equals(resources.requireExactReadScopesInCurrentTransaction(proofs))) {
                throw new BusinessException(409, "Delegation resource scope changed");
            }
            return null;
        }
        if (!com.easyshell.server.ai.tool.scope.ResourceScopes.isBound(context.scope())) {
            if (!(context.scope() instanceof AiToolContext.Global)
                    || session.getResourceAgentId() != null || session.getWorkspaceClusterId() != null) {
                throw new BusinessException(409, "Delegation scope does not match parent session");
            }
            return null;
        }
        var proof = com.easyshell.server.ai.tool.scope.ResourceScopes.parentProof(context.scope());
        String binding = proof.resourceAgentId();
        boolean workspaceRoot = creatingChild && session.getParentSessionId() == null
                && session.getResourceAgentId() == null && session.getWorkspaceClusterId() != null;
        if (!Objects.equals(binding, session.getResourceAgentId()) && !workspaceRoot) {
            throw new BusinessException(409, "Delegation scope does not match parent session");
        }
        if (session.getWorkspaceClusterId() != null
                && (proof.resourceType() != com.easyshell.server.ai.resource.ResourceType.CLUSTER
                || !session.getWorkspaceClusterId().toString().equals(proof.resourceId()))) {
            throw new BusinessException(409, "Delegation scope does not match workspace cluster");
        }
        // Joins this writable RC transaction: resource identity, membership revision and all host
        // generations must match the frozen proof before local child persistence/execution admission.
        var current = resources.requireExactReadScopeInCurrentTransaction(proof);
        if (!proof.equals(current)) throw new BusinessException(409, "Delegation resource scope changed");
        return binding;
    }

    @Transactional
    public Long complete(AiToolContext context, String content, String status) {
        return complete(context, content, status, List.of());
    }

    @Transactional
    public Long complete(AiToolContext context, String content, String status, List<AiChatSegmentVO> segments) {
        var session = sessions.findByIdForUpdate(context.sessionId()).orElseThrow();
        if (session.getParentSessionId() == null) throw new IllegalStateException("Delegated session required");
        requireFrozenScope(session, context);
        var message = new AiChatMessage();
        message.setSessionId(context.sessionId());
        message.setRole("assistant");
        message.setContent(filter.filter(content == null ? "" : content));
        message.setProcessData(ChatMessageServerSegments.encodeDelegated(segments, terminalStatus(status), filter));
        messages.save(message);
        if (shellInvocations != null) {
            shellInvocations.bindAssistantMessage(context.sessionId(), message.getId(), segments);
        }
        session.setMessageCount(Math.toIntExact(messages.countBySessionId(context.sessionId())));
        sessions.save(session);
        AiChatRuns.auditDelegated(() -> audit.logSync(context.userId(), null, "AI_DELEGATE_COMPLETE",
                "ai_chat_session", context.sessionId(), "parentSessionId=" + session.getParentSessionId(),
                context.sourceIp(), status));
        return message.getId();
    }

    private String terminalStatus(String status) {
        if (!java.util.Set.of("success", "waiting_input", "failed", "cancelled", "unknown").contains(status)) {
            throw new IllegalArgumentException("Invalid delegation terminal status");
        }
        return status;
    }
}
