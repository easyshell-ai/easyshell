package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.extension.SkillReferences;
import com.easyshell.server.ai.model.dto.AiModelSelection;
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
        org.springframework.beans.BeanUtils.copyProperties(this, copy, "run", "responseContent", "executionPlan",
                "targetAgentIds", "history", "resume");
        copy.history = history == null ? null : new ArrayList<>(history);
        copy.targetAgentIds = targetAgentIds == null ? null : new ArrayList<>(targetAgentIds);
        copy.executionPlan = executionPlan == null ? null : executionPlan.copy();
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
    /** Optional reasoning/thinking effort override: low, medium, high (null/blank = provider default). */
    private String reasoningEffort;
    /** Only explicit investigation settings may override a plan agent's own defaults. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private AiModelSelection planModelOverride;
    private boolean enableTools = true;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean interactiveChat;
    /** Admission establishes the source independently of the legacy chat UI flag. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean siteInteractive;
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
    /** Server-derived project knowledge snapshot for this submission; never model-supplied. */
    private String knowledgeContext;

    /** Legacy transport field, ignored by OrchestratorEngine. Remaining callers/config DTOs need cleanup. */
    @Deprecated
    private int maxIterations;
    /** Maximum consecutive errors. The caller reads this value from AgenticConfigService. */
    private int maxConsecutiveErrors;
    /** Legacy transport field, ignored by OrchestratorEngine. Remaining callers/config DTOs need cleanup. */
    @Deprecated
    private int maxToolCalls;

    private String responseContent;
    /** Internal subscription lifetime; never part of the HTTP contract. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private OrchestrationRun run;

    /** Pre-generated execution plan (set by planning phase) */
    private ExecutionPlan executionPlan;
    /** Whether the user has confirmed the plan */
    private boolean planConfirmed = false;
    /** Skip planning phase — go directly to agentic loop */
    private boolean skipPlanning = false;
    /** Server-only continuation state for a resumed main loop. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ContinuationResume resume;
    /** Server-derived facts needed if this loop has to suspend. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private com.easyshell.server.ai.adaptive.TaskType continuationTaskType;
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
    /** Set by PlanExecutor when a synchronous child stops for input. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private DelegationWait delegationWait;

    public record DelegationWait(int stepIndex, String childSessionId, String childRunId,
                                 String childContinuationId) { }
}
