package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ModelCapabilities;
import lombok.Data;
import org.springframework.ai.chat.messages.Message;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

@Data
public class OrchestratorRequest {
    private com.easyshell.server.ai.context.ChatExecutionMode executionMode = com.easyshell.server.ai.context.ChatExecutionMode.BUILD;
    public OrchestratorRequest subscriptionCopy() {
        OrchestratorRequest copy = new OrchestratorRequest();
        org.springframework.beans.BeanUtils.copyProperties(this, copy, "run",
                "targetAgentIds", "history", "resume", "instructions");
        copy.history = history == null ? null : new ArrayList<>(history);
        copy.targetAgentIds = targetAgentIds == null ? null : new ArrayList<>(targetAgentIds);
        return copy;
    }
    private String sessionId;
    /** Server-owned inherited scope. Never populated from user/model request fields. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.easyshell.server.ai.tool.scope.AiToolContext toolContext;
    private String userMessage;
    private String selectedMcpId;
    private String selectedKnowledgeBaseId;
    private Long userId;
    private String sourceIp;
    private String agentKey;
    private String provider;
    private String model;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ModelCapabilities capabilities = ModelCapabilities.UNKNOWN;

    void useModel(ChatModelFactory.ResolvedModel resolved) {
        provider = resolved.provider();
        model = resolved.model();
        capabilities = resolved.capabilities();
    }

    /** Optional reasoning/thinking effort override: low, medium, high (null/blank = provider default). */
    private String reasoningEffort;
    private boolean enableTools = true;
    /** A server-admitted response to a committed draft decision, never a new user turn. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean draftReceipt;

    public boolean isEnableTools() {
        return enableTools && !draftReceipt;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean interactiveChat;
    /** Admission establishes the source independently of the legacy chat UI flag. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean siteInteractive;
    /** Ordinary account-scoped relay admission. Never evidence of a direct human action. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean relayChat;
    /** True only for the worker's initial turn, including its own resumed attempts. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean operationsStartup;
    /** Reconstructed from the original direct input, including after a suspended turn. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean investigationRetry;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private final java.util.Map<Message, InstructionSet.Snapshot> instructions = new java.util.IdentityHashMap<>();
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String incidentRef;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String viewerZone;
    /** A direct submission and its later tool preparation share the same calendar day. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Clock admissionCalendar;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean reviewOnly;
    /** A retrieval turn may explain a source in model text but may not take actions. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean retrievalOnly;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private SkillReferences.Selection selectedSkill;
    /** One subscription only. Never copy or serialize the transient material bindings. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.EqualsAndHashCode.Exclude
    @lombok.ToString.Exclude
    private final SkillReferences skillReferences = new SkillReferences();

    public boolean readOnlyTurn() {
        return reviewOnly || retrievalOnly || connectorId != null || selectedKnowledgeBaseId != null || selectedSkill != null;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    private String connectorId;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ContinuationPayload.TurnState turnState;
    /** Interactive top-level Chat with one trusted selected host, not a delegated or scheduled run. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean interactiveHostInventory;
    private List<String> targetAgentIds;
    private List<Message> history = new ArrayList<>();
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    @lombok.EqualsAndHashCode.Exclude
    private java.util.function.Function<RequestWindow, HistoryCheckpoint> compaction;

    /** The checkpoint covers a durable prefix, never live references or the active tool exchange. */
    public record HistoryCheckpoint(long keepFrom, String text, Long checkpointId) {
        public HistoryCheckpoint(long keepFrom, String text) { this(keepFrom, text, null); }

        public org.springframework.ai.chat.messages.UserMessage message() {
            var metadata = new java.util.HashMap<String, Object>();
            metadata.put(ContinuationPayload.REFERENCE, ContinuationPayload.CHECKPOINT);
            metadata.put("keepFrom", keepFrom);
            if (checkpointId != null) metadata.put("checkpointId", checkpointId);
            return org.springframework.ai.chat.messages.UserMessage.builder().text(text).metadata(metadata).build();
        }
    }
    /** Server-derived project knowledge snapshot for this submission; never model-supplied. */
    private String knowledgeContext;

    /** Internal subscription lifetime; never part of the HTTP contract. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private OrchestrationRun run;

    /** Server-only continuation state for a resumed main loop. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ContinuationResume resume;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private List<ContinuationPayload.TaskObservation> resumedTasks = List.of();
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String continuationFingerprint;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String continuationAuthorizationDigest;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String continuationRuntimeDigest;

    public com.easyshell.server.ai.service.AiChatContinuationService.Fingerprint continuationFingerprintParts() {
        return new com.easyshell.server.ai.service.AiChatContinuationService.Fingerprint(
                continuationAuthorizationDigest, continuationRuntimeDigest, continuationFingerprint);
    }
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ContinuationPayload.SubAgentSpec subAgent;
}
