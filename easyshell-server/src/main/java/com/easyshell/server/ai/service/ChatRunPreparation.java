package com.easyshell.server.ai.service;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.knowledge.external.ConnectorService;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.ChatResourceSelection;
import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.ChatAdmission;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

import static com.easyshell.server.ai.service.AiChatService.executionMode;

/** One validated draft. Both stream preflight and actual admission check the same selection rules. */
record ChatRunPreparation(AiChatRequest request, ChatLaunch launch, String filtered, ChatSessionLinks links,
                          List<String> attachmentIds) {
    // Malformed legacy directives are plain text to ChatResourceSelection, but never an external query.
    private static final java.util.regex.Pattern RESOURCE_DIRECTIVE =
            java.util.regex.Pattern.compile("@(?:skill|mcp|knowledge|record|block):");

    static ChatRunPreparation validate(AiChatRequest request, ChatLaunch launch, boolean canCancel,
                                       SensitiveDataFilter sensitiveDataFilter, JdbcTemplate jdbc) {
        boolean startup = taskStart(launch);
        var attachments = request.getAttachmentIds() == null ? List.<String>of() : new ArrayList<>(request.getAttachmentIds());
        if (Boolean.TRUE.equals(request.getPlanConfirmed())) throw new ChatAdmissionRejection(409, "CHAT_PLAN_RETIRED");
        if (request.getDeliveryKey() != null) throw new ChatAdmissionRejection(400, "Queue delivery key not valid for runs");
        if (request.getExpectedRunId() != null) throw new ChatAdmissionRejection(400, "expectedRunId requires a steer");
        if (request.getCancelQuestion() != null && (!canCancel || startup
                || normalizedSessionId(request.getSessionId()) == null || request.getIncidentRef() != null)) {
            throw AiChatContinuationService.waitConflict();
        }
        if (request.getAutoApprove() != null) AiAutoApproveService.validate(request.getAutoApprove(), true);
        String zone = request.getViewerZone();
        if (!startup && request.isSiteSubmission() && zone != null && !zone.isBlank()) {
            com.easyshell.server.common.time.ScheduleCalendar.region(zone);
        }
        var selection = validateReferences(request, startup, attachments);
        String filtered = sensitiveDataFilter.filter(request.getMessage());
        if (selection.referenceSelected()) {
            // Redaction must never turn a read-only draft into an ordinary Build instruction.
            var effective = ChatResourceSelection.parse(filtered);
            if (effective.invalidReference() || effective.query().isBlank()
                    || !Objects.equals(selection.recordRef(), effective.recordRef())
                    || !Objects.equals(selection.blockRef(), effective.blockRef())) {
                throw new ChatAdmissionRejection(400, "INVALID_CHAT_REFERENCE");
            }
        }
        var links = ChatSessionLinks.read(jdbc, request.getSessionId());
        if (links.generation() != null) throw new ChatAdmissionRejection(409, "FINDING_GENERATION_PROTECTED");
        if (request.getCancelQuestion() != null && !links.equals(ChatSessionLinks.NONE)) {
            throw AiChatContinuationService.waitConflict();
        }
        if (links.incidentRef() != null) {
            if (!startup && !request.isSiteSubmission()) throw new ChatAdmissionRejection(403, "Interactive review required");
            if (request.getConnectorId() != null) throw new ChatAdmissionRejection(400, "Invalid knowledge source selection");
        }
        return new ChatRunPreparation(request, launch, filtered, links, attachments);
    }

    private static ChatResourceSelection validateReferences(AiChatRequest request, boolean startup, List<String> attachments) {
        var selection = startup ? ChatResourceSelection.literal(request.getMessage()) : ChatResourceSelection.parse(request.getMessage());
        if (selection.invalidReference()) throw new ChatAdmissionRejection(400, "INVALID_CHAT_REFERENCE");
        String connector = request.getConnectorId();
        if ((selection.referenceSelected() || request.getIncidentRef() != null || connector != null)
                && (startup || !request.isSiteSubmission())) {
            throw new ChatAdmissionRejection(403, "Interactive selection required");
        }
        if (selection.referenceSelected()) {
            if (Boolean.FALSE.equals(request.getEnableTools())) {
                throw new ChatAdmissionRejection(403, "Enable chat tools to use a reference");
            }
            if (selection.query().isBlank() || connector != null || request.getIncidentRef() != null
                    || !attachments.isEmpty()) {
                throw new ChatAdmissionRejection(400, "INVALID_CHAT_REFERENCE");
            }
        }
        if (connector != null && (!ConnectorService.validSelection(connector)
                || Boolean.FALSE.equals(request.getEnableTools())
                || !attachments.isEmpty()
                || selection.selected() || selection.query().isBlank()
                || RESOURCE_DIRECTIVE.matcher(selection.query().stripLeading()).lookingAt()
                || request.getIncidentRef() != null)) {
            throw new ChatAdmissionRejection(400, "Invalid knowledge source selection");
        }
        return selection;
    }

    private static boolean taskStart(ChatLaunch launch) {
        return launch == ChatLaunch.Entry.OPERATIONS || launch instanceof ChatLaunch.Investigation;
    }

    boolean configurationFollowUp() {
        return launch != ChatLaunch.Entry.OPERATIONS && links.configuration();
    }

    boolean report() {
        return launch instanceof ChatLaunch.Report;
    }

    void requireScope(ChatAdmission admission) {
        var selection = taskStart(launch) ? ChatResourceSelection.literal(filtered) : ChatResourceSelection.parse(filtered);
        if (selection.selected() && selection.query().isBlank()) {
            throw new ChatAdmissionRejection(400, "Enter a message to use the selected resources");
        }
        boolean extensionSelection = selection.skillId() != null || selection.mcpId() != null;
        if (extensionSelection && (!(admission instanceof ChatAdmission.GlobalChat)
                || executionMode(request) != ChatExecutionMode.BUILD && (selection.skillId() != null || !request.isSiteSubmission())
                || request.getTargetAgentIds() != null
                || request.getWorkspaceClusterId() != null
                || (admission.session() != null && admission.session().getWorkspaceClusterId() != null))) {
            throw new ChatAdmissionRejection(403, "Extension selection unavailable for this scope or mode");
        }
        if (Boolean.FALSE.equals(request.getEnableTools()) && (selection.mcpId() != null || selection.knowledgeId() != null)) {
            throw new ChatAdmissionRejection(403, "Enable chat tools to use the selected MCP connection or knowledge base");
        }
    }

    void populate(OrchestratorRequest turn, AiChatSession session) {
        if (!taskStart(launch) && request.isSiteSubmission()) {
            turn.setSiteInteractive(true);
            turn.setViewerZone(request.getViewerZone());
            turn.setConnectorId(request.getConnectorId());
        }
        turn.setInvestigationRetry(launch instanceof ChatLaunch.Investigation start && start.failedRunId() != null);
        turn.setRelayChat(request.isRelayChat() && ChatSessionLinks.NONE.equals(links)
                && !Boolean.FALSE.equals(request.getEnableTools()));
        turn.setExecutionMode(executionMode(request));
        turn.setSessionId(session.getId());
        turn.setUserMessage(report() ? "" : filtered);
        turn.setProvider(request.getProvider() != null ? request.getProvider() : session.getProvider());
        turn.setModel(request.getModel());
        turn.setReasoningEffort(request.getReasoningEffort());
        turn.setAgentKey(request.getAgentKey());
        turn.setEnableTools(!Boolean.FALSE.equals(request.getEnableTools()));
    }

    void applyWorkspace(OrchestratorRequest turn, AiChatSession session, WorkspaceTargetResolver.Capture workspaceCapture,
                        Map<String, Long> admittedTargets) {
        if (admittedTargets != null) requireExactSelection(workspaceCapture, admittedTargets);
        turn.setInteractiveChat(request.isInteractiveChat() && session.getParentSessionId() == null
                && session.getWorkspaceClusterId() == null && session.getResourceAgentId() == null
                && workspaceCapture == null && request.getTargetAgentIds() == null);
        turn.setInteractiveHostInventory(request.isInteractiveChat() && workspaceCapture != null
                && isSingleHostInventorySession(session, workspaceCapture.context()));
        if (workspaceCapture != null) {
            turn.setToolContext(workspaceCapture.context().withExecutionMode(executionMode(request)));
            turn.setEnableTools(turn.isEnableTools() && (workspaceCapture.hasHosts() || turn.isSiteInteractive()
                    || turn.isRelayChat()));
        }
    }

    private static void requireExactSelection(WorkspaceTargetResolver.Capture capture, Map<String, Long> admitted) {
        var scope = capture == null ? null : capture.context().scope();
        if (!(scope instanceof AiToolContext.Hosts || scope instanceof AiToolContext.Selected)) {
            throw BusinessException.coded(409, "HOST_SELECTION_CHANGED");
        }
        var selected = ResourceScopes.selectedHosts(scope);
        if (selected.size() != admitted.size() || selected.stream().anyMatch(host ->
                !Objects.equals(admitted.get(host.hostId()), host.generation()))) {
            throw BusinessException.coded(409, "HOST_SELECTION_CHANGED");
        }
    }

    static boolean isSingleHostInventorySession(AiChatSession session, AiToolContext context) {
        return session.getParentSessionId() == null && session.getResourceAgentId() == null
                && session.getWorkspaceClusterId() == null
                && context.scope() instanceof AiToolContext.Hosts hosts
                && hosts.value().selectedHosts().size() == 1;
    }

    static List<String> deliveryTargets(AiChatSession session, AiToolContext context) {
        // Resource chats require their binding alone. A workspace instead inherits exactly the
        // captured members, including zero, so a queued steer cannot pick up later additions.
        if (session.getResourceAgentId() != null || context == null || context.scope() instanceof AiToolContext.Global) {
            return null;
        }
        return ResourceScopes.selectedHosts(context.scope()).stream().map(host -> host.hostId()).toList();
    }

    static AiChatRuns.DeliverySettings deliverySettings(AiChatRequest request,
            AiChatSession session, AiToolContext context) {
        String provider = request.getProvider() != null && !request.getProvider().isBlank()
                ? request.getProvider() : session.getProvider();
        return new AiChatRuns.DeliverySettings(provider, request.getModel(),
                deliveryTargets(session, context),
                executionMode(request).name(), request.getAgentKey(), request.getEnableTools());
    }

    static AiChatRuns.DeliverySettings deliverySettings(OrchestratorRequest request, List<String> targets) {
        return new AiChatRuns.DeliverySettings(request.getProvider(), request.getModel(),
                targets, request.getExecutionMode() == null ? null : request.getExecutionMode().name(),
                request.getAgentKey(), request.isEnableTools());
    }

    static String normalizedSessionId(String sessionId) {
        return sessionId == null || sessionId.isBlank() ? null : sessionId;
    }
}
