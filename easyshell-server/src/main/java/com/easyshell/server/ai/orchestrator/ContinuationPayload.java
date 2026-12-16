package com.easyshell.server.ai.orchestrator;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.easyshell.server.ai.capability.TurnToolContext;
import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.model.dto.AiModelSelection;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Self-owned serialization format for a suspended run. Spring AI message objects are never
 * serialized directly, so a library upgrade cannot silently change a stored continuation.
 */
public record ContinuationPayload(
        int payloadVersion,
        String sourceIp,
        String executionMode,
        String agentKey,
        String provider,
        String model,
        boolean enableTools,
        String taskType,
        ScopePayload scope,
        List<MessagePayload> messages,
        List<ToolCallPayload> turnToolCalls,
        List<ToolResponsePayload> completedResponses,
        String pendingToolCallId,
        List<ToolCallPayload> remainingCalls,
        LoopPayload loop,
        GuardPayload repeatedGuard,
        ExecutionPlan plan,
        SubAgentSpec subAgent,
        int delegationStep,
        String selectedMcpId,
        String selectedKnowledgeBaseId,
        @JsonInclude(JsonInclude.Include.NON_NULL) String pendingInvocationId) {

    public static final int CURRENT_VERSION = 2;

    public ContinuationPayload(int payloadVersion, String sourceIp, String executionMode, String agentKey,
                               String provider, String model, boolean enableTools, String taskType, ScopePayload scope,
                               List<MessagePayload> messages, List<ToolCallPayload> turnToolCalls,
                               List<ToolResponsePayload> completedResponses, String pendingToolCallId,
                               List<ToolCallPayload> remainingCalls, LoopPayload loop, GuardPayload repeatedGuard,
                               ExecutionPlan plan, SubAgentSpec subAgent, int delegationStep, String selectedMcpId,
                               String selectedKnowledgeBaseId) {
        this(payloadVersion, sourceIp, executionMode, agentKey, provider, model, enableTools, taskType, scope, messages,
                turnToolCalls, completedResponses, pendingToolCallId, remainingCalls, loop, repeatedGuard, plan,
                subAgent, delegationStep, selectedMcpId, selectedKnowledgeBaseId, null);
    }

    public record ScopePayload(String kind, ResourceScope resource, List<ResourceScope> proofs,
                               ResourceScope parent, List<ResourceScope.HostTarget> selectedHosts) { }

    public record MessagePayload(String role, String text, List<ToolCallPayload> toolCalls,
                                 List<ToolResponsePayload> toolResponses, Long attachmentMessageId,
                                 @JsonInclude(JsonInclude.Include.NON_NULL) String providerReasoning) {
        public MessagePayload(String role, String text, List<ToolCallPayload> toolCalls,
                              List<ToolResponsePayload> toolResponses, Long attachmentMessageId) {
            this(role, text, toolCalls, toolResponses, attachmentMessageId, null);
        }

        public AssistantMessage restoreAssistant() {
            var builder = AssistantMessage.builder().content(text == null ? "" : text)
                    .toolCalls(toolCalls.stream()
                            .map(call -> new AssistantMessage.ToolCall(call.id(), call.type(), call.name(), call.arguments()))
                            .toList());
            if (providerReasoning != null) builder.reasoning(ReasoningPart.of(providerReasoning));
            return builder.build();
        }
    }

    public record ToolCallPayload(String id, String type, String name, String arguments) { }

    public record ToolResponsePayload(String id, String name, String responseData) { }

    public record LoopPayload(int iteration, int consecutiveErrors, int totalToolCalls, String fullResponseText,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String reasoningEffort,
                              @JsonInclude(JsonInclude.Include.NON_NULL) AiModelSelection planModelOverride) {
        public static LoopPayload forPlan(OrchestratorRequest request) {
            return new LoopPayload(0, 0, 0, "", request.getReasoningEffort(), request.getPlanModelOverride());
        }

        public LoopPayload(int iteration, int consecutiveErrors, int totalToolCalls, String fullResponseText,
                           String reasoningEffort) {
            this(iteration, consecutiveErrors, totalToolCalls, fullResponseText, reasoningEffort, null);
        }

        public LoopPayload(int iteration, int consecutiveErrors, int totalToolCalls, String fullResponseText) {
            this(iteration, consecutiveErrors, totalToolCalls, fullResponseText, null);
        }
    }

    /** This envelope follows the guard through every hand-off, including a second suspension. */
    public record GuardPayload(Map<String, Integer> counts, List<String> prompted,
                               @JsonInclude(JsonInclude.Include.NON_NULL) TurnState turnState) {
        public GuardPayload(Map<String, Integer> counts, List<String> prompted) {
            this(counts, prompted, null);
        }
    }

    public record TurnState(boolean siteInteractive, String incidentRef, String viewerZone, boolean reviewOnly,
                            String connectorId, boolean interactiveChat, boolean interactiveHostInventory,
                            TurnToolContext.State tools,
                            @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean retrievalOnly,
                            @JsonInclude(JsonInclude.Include.NON_NULL) SkillReferences.Selection selectedSkill) {
        public TurnState(boolean siteInteractive, String incidentRef, String viewerZone, boolean reviewOnly,
                         String connectorId, boolean interactiveChat, boolean interactiveHostInventory,
                         TurnToolContext.State tools) {
            this(siteInteractive, incidentRef, viewerZone, reviewOnly, connectorId, interactiveChat,
                    interactiveHostInventory, tools, false, null);
        }

        static TurnState capture(OrchestratorRequest request, TurnToolContext.State tools) {
            return new TurnState(request.isSiteInteractive(), request.getIncidentRef(), request.getViewerZone(),
                    request.isReviewOnly(), request.getConnectorId(), request.isInteractiveChat(),
                    request.isInteractiveHostInventory(), tools, request.isRetrievalOnly(), request.getSelectedSkill());
        }

        static TurnState child(TurnToolContext.State tools) {
            return new TurnState(false, null, null, false, null, false, false, tools);
        }

        void restore(OrchestratorRequest request) {
            request.setSiteInteractive(siteInteractive);
            request.setIncidentRef(incidentRef);
            request.setViewerZone(viewerZone);
            request.setReviewOnly(request.isReviewOnly() || reviewOnly || incidentRef != null);
            request.setRetrievalOnly(request.isRetrievalOnly() || retrievalOnly || connectorId != null || selectedSkill != null);
            request.setSelectedSkill(selectedSkill);
            if (connectorId != null) request.setConnectorId(connectorId);
            request.setInteractiveChat(interactiveChat);
            request.setInteractiveHostInventory(interactiveHostInventory && request.isInteractiveHostInventory());
            request.setTurnState(this);
        }
    }

    public TurnState turnState() {
        return payloadVersion == CURRENT_VERSION && repeatedGuard != null ? repeatedGuard.turnState() : null;
    }

    /** Frozen child definition; never re-resolved from current settings on resume. */
    public record SubAgentSpec(String name, String systemPrompt, String permissions,
                               String modelProvider, String modelName) {
        public String hash() {
            return String.join("\n", name == null ? "" : name,
                    systemPrompt == null ? "" : systemPrompt,
                    permissions == null ? "" : permissions,
                    modelProvider == null ? "" : modelProvider,
                    modelName == null ? "" : modelName);
        }
    }

    public static ScopePayload scope(AiToolContext.Scope scope) {
        if (scope instanceof AiToolContext.Global) return new ScopePayload("GLOBAL", null, List.of(), null, List.of());
        if (scope instanceof AiToolContext.Hosts hosts) {
            return new ScopePayload("HOSTS", null, List.copyOf(hosts.value().proofs()), null, List.of());
        }
        if (scope instanceof AiToolContext.Selected selected) {
            return new ScopePayload("SELECTED", null, List.of(), selected.value().parentProof(),
                    List.copyOf(selected.value().selectedHosts()));
        }
        if (scope instanceof AiToolContext.Resource resource) {
            return new ScopePayload("RESOURCE", resource.value(), List.of(), null, List.of());
        }
        throw new IllegalArgumentException("Unknown tool scope");
    }

    public AiToolContext.Scope restoredScope() {
        return switch (scope.kind()) {
            case "GLOBAL" -> new AiToolContext.Global();
            case "HOSTS" -> new AiToolContext.Hosts(
                    new com.easyshell.server.ai.tool.scope.HostSelection(scope.proofs()));
            case "SELECTED" -> new AiToolContext.Selected(
                    new com.easyshell.server.ai.tool.scope.ResourceSelection(scope.parent(),
                            scope.selectedHosts()));
            case "RESOURCE" -> new AiToolContext.Resource(scope.resource());
            default -> throw new IllegalArgumentException("Unknown serialized tool scope");
        };
    }

    public AiToolContext toolContext(String sessionId, Long userId) {
        return new AiToolContext(userId, sourceIp, sessionId, restoredScope(),
                com.easyshell.server.ai.context.ChatExecutionMode.valueOf(executionMode));
    }

    public static List<MessagePayload> messages(List<Message> messages) {
        List<MessagePayload> result = new ArrayList<>();
        for (Message message : messages) result.add(message(message));
        return List.copyOf(result);
    }

    public static final String REFERENCE = "easyshellReference";
    static final String MATERIAL_UNAVAILABLE = "{\"status\":\"MATERIAL_UNAVAILABLE\","
            + "\"message\":\"The call already finished. Its material cannot be verified now. Do not repeat actions.\"}";

    /** Rebuild policy on resume. Never persist a prefetch, skill, summary or old source body for reinjection. */
    static List<MessagePayload> forSuspension(List<Message> messages) {
        var result = new ArrayList<MessagePayload>();
        for (var message : messages) {
            if (message instanceof SystemMessage || message.getMetadata().containsKey(REFERENCE)) continue;
            if (message instanceof ToolResponseMessage response) {
                result.add(new MessagePayload("tool", null, List.of(),
                        response.getResponses().stream().map(ContinuationPayload::safeResponse).toList(), null));
            } else {
                result.add(message(message));
            }
        }
        return List.copyOf(result);
    }

    static ToolResponsePayload safeResponse(ToolResponseMessage.ToolResponse response) {
        if ("findCapabilities".equals(response.name())) return response(response);
        return new ToolResponsePayload(response.id(), response.name(), MATERIAL_UNAVAILABLE);
    }

    public static MessagePayload message(Message message) {
        if (message instanceof SystemMessage system) {
            return new MessagePayload("system", system.getText(), List.of(), List.of(), null);
        }
        if (message instanceof UserMessage user) {
            Object attachment = user.getMetadata() == null ? null
                    : user.getMetadata().get("attachmentMessageId");
            return new MessagePayload("user", user.getText(), List.of(), List.of(),
                    attachment instanceof Number number ? number.longValue() : null);
        }
        if (message instanceof AssistantMessage assistant) {
            List<ToolCallPayload> calls = assistant.getToolCalls() == null ? List.of()
                    : assistant.getToolCalls().stream()
                    .map(call -> new ToolCallPayload(call.id(), call.type(), call.name(), call.arguments()))
                    .toList();
            // Only our own replay messages contain provider reasoning. This is continuation state,
            // cleared on resume, not part of the conversation transcript or event stream.
            var reasoning = assistant.getReasoning();
            return new MessagePayload("assistant", assistant.getText(), calls, List.of(), null,
                    reasoning.isEmpty() ? null : reasoning.stream().map(ReasoningPart::text)
                            .collect(java.util.stream.Collectors.joining()));
        }
        if (message instanceof ToolResponseMessage tools) {
            List<ToolResponsePayload> responses = tools.getResponses().stream()
                    .map(response -> new ToolResponsePayload(response.id(), response.name(),
                            response.responseData()))
                    .toList();
            return new MessagePayload("tool", null, List.of(), responses, null);
        }
        throw new IllegalArgumentException("Unsupported message type in continuation: "
                + message.getClass().getSimpleName());
    }

    public static ToolCallPayload call(AssistantMessage.ToolCall call) {
        return new ToolCallPayload(call.id(), call.type(), call.name(), call.arguments());
    }

    public static ToolResponsePayload response(ToolResponseMessage.ToolResponse response) {
        return new ToolResponsePayload(response.id(), response.name(), response.responseData());
    }

    public AssistantMessage.ToolCall toolCall(ToolCallPayload call) {
        return new AssistantMessage.ToolCall(call.id(), call.type(), call.name(), call.arguments());
    }
}
