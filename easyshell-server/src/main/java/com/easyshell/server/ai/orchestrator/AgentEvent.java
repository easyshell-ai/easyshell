package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.assistant.GuardedAnswer;
import com.easyshell.server.ai.service.ChatMessageServerSegments;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * SSE event emitted during multi-agent orchestration.
 * Each event type maps to a distinct frontend rendering component.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentEvent {

    public enum Type {
        /** Session info (sessionId) — first event */
        SESSION,
        /** Execution plan created */
        PLAN,
        /** Agent step starting */
        STEP_START,
        /** Agent thinking / reasoning text (streamed tokens) */
        THINKING,
        /** Provider reasoning activity, without the model's private text. */
        MODEL_REASONING,
        /** The resolved primary model returned its first response for this run. */
        MODEL_USED,
        /** Tool being called */
        TOOL_CALL,
        /** Tool returned result */
        TOOL_RESULT,
        /** Final content chunk (streamed tokens) */
        CONTENT,
        FACTS,
        /** Agent step completed */
        STEP_COMPLETE,
        /** Agentic loop iteration start */
        ITERATION_START,
        /** Historical reflection event retained for replay. */
        REFLECTION,
        /** Sub-task started (delegated to child agent) */
        SUBTASK_STARTED,
        /** Sub-task completed */
        SUBTASK_COMPLETED,
        /** Needs human approval */
        APPROVAL,
        /** A platform mutation is waiting for exact-intent confirmation. */
        PLATFORM_OPERATION_CONFIRMATION,
        /** The run stopped to wait for a durable user answer and will resume in a new run. */
        AWAITING_INPUT,
        /** Pre-steer assistant output was sealed and pending steers were admitted for this model round. */
        STEER_ADMITTED,
        /** A durable steer was written to history and acknowledged by the model this turn. */
        STEER_APPLIED,
        /** Complete response */
        DONE,
        /** Error occurred */
        ERROR,

        /** Plan awaiting user confirmation */
        PLAN_AWAIT_CONFIRMATION,
        /** User confirmed the plan */
        PLAN_CONFIRMED,
        /** User rejected the plan */
        PLAN_REJECTED,
        /** Step is being retried */
        STEP_RETRY,
        /** Plan execution summary */
        PLAN_SUMMARY,
        /** Review/verification started */
        REVIEW_START,
        /** Review/verification completed */
        REVIEW_COMPLETE,
        /** Parallel execution group started */
        PARALLEL_START,
        /** Parallel execution progress update */
        PARALLEL_PROGRESS,
        /** Parallel execution group completed */
        PARALLEL_COMPLETE,

        // Phase 3 additions
        MEMORY_RETRIEVED,
        SOP_MATCHED,
        SOP_APPLIED,
        TASK_CLASSIFIED,
        STEP_CHECKPOINT,
        STEP_CONDITION_EVAL,
        VARIABLE_SET
    }

    /** Event type — maps to SSE event field */
    private Type type;

    /** Which agent emitted this event */
    private String agent;

    /** Current step index (for STEP_START / STEP_COMPLETE) */
    private Integer stepIndex;

    /** Step description */
    private String stepDescription;

    /** Text content (for THINKING, CONTENT, ERROR) */
    private String content;
    private GuardedAnswer.Facts facts;

    public enum Failure {
        MODEL_STREAM_TIMEOUT, MODEL_REASONING_OUTPUT_LIMIT, MODEL_UNCONSUMED_GENERATION,
        MODEL_EMPTY_RESPONSE, MODEL_REQUEST_FAILED, MODEL_MEDIA_UNSUPPORTED, MODEL_TOOL_LIMIT_EXCEEDED,
        MODEL_CONTEXT_WINDOW_EXCEEDED, ATTACHMENT_MATERIAL_UNAVAILABLE,
        CHAT_CONTINUATION_FAILED, CHAT_RUN_FAILED, CHILD_RESPONSE_AUDIT_FAILED
    }

    private Failure errorCode;

    /** Tool name (for TOOL_CALL, TOOL_RESULT) */
    private String toolName;

    /** Tool arguments as JSON string (for TOOL_CALL) */
    private String toolArgs;

    /** Tool result text (for TOOL_RESULT) */
    private String toolResult;

    /** Exact invocation identity; absent for legacy text-only factories. */
    private String callId;

    private ToolOutcome toolOutcome;

    public ToolOutcome getToolOutcome() {
        return (type == Type.TOOL_RESULT || type == Type.AWAITING_INPUT) && toolOutcome != null
                && toolOutcome.matches(callId, toolName) ? toolOutcome : null;
    }

    private TrustedWorkflowDraftResult workflowDraftResult;

    /** Execution plan (for PLAN event) */
    private com.fasterxml.jackson.databind.JsonNode plan;

    /** Session ID (for SESSION event) */
    private String sessionId;

    /** Server-generated identifier for the pending plan confirmation. */
    private String planId;

    /** Chat message id for STEER_APPLIED / sealed assistant id for STEER_ADMITTED. */
    private Long messageId;

    /** Server createdAt timestamp of the sealed assistant message on STEER_ADMITTED. */
    private String sealedCreatedAt;

    /** Server-ordered segments for the sealed assistant message on STEER_ADMITTED. */
    private List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> segments;

    /** Timeline role of the confirmed message on STEER_APPLIED. */
    private String messageRole;

    /** Already persisted timeline entries on STEER_ADMITTED. */
    private List<AdmittedSteer> admittedSteers;

    public record AdmittedSteer(Long messageId, String content, String createdAt, String role) {}

    /** Suspension facts: QUESTION, RISK_CONFIRMATION, REPEATED_CALL or PLAN_CONFIRMATION. */
    private String waitKind;
    private String waitRef;

    /** Approval request details */
    private Map<String, Object> approvalData;
    private Map<String, Object> platformOperationData;

    private Integer iteration;
    private Integer maxIterations;
    private Integer iterationToolCallCount;
    private Boolean reasoningActive;
    private String actualModel;

    /** Parallel group number (for PARALLEL_* events) */
    private Integer parallelGroup;
    /** Total tasks in parallel group */
    private Integer totalTasks;
    /** Completed tasks in parallel group */
    private Integer completedTasks;

    private Map<String, String> metadata;

    public String getToolArgs() {
        return ChatMessageServerSegments.displayArgs(toolName, toolArgs);
    }

    public String getToolResult() {
        return ChatMessageServerSegments.displayResult(toolName, toolResult);
    }

    public String getContent() {
        return ChatMessageServerSegments.privatePayload(toolName, content) ? null : content;
    }

    // -- Factory methods --

    public static AgentEvent session(String sessionId) {
        return AgentEvent.builder().type(Type.SESSION).sessionId(sessionId).build();
    }

    public static AgentEvent modelReasoning(boolean active) {
        return AgentEvent.builder().type(Type.MODEL_REASONING).reasoningActive(active).build();
    }

    public static AgentEvent modelUsed(String sessionId, String model) {
        return AgentEvent.builder().type(Type.MODEL_USED).sessionId(sessionId)
                .actualModel(com.easyshell.server.ai.config.PromptSettings.safeText(model)).build();
    }

    public static AgentEvent toolCall(String toolName, String toolArgs, String agent) {
        return AgentEvent.builder().type(Type.TOOL_CALL).toolName(toolName).toolArgs(toolArgs).agent(agent).build();
    }

    public static AgentEvent toolResult(String toolName, String result, String agent) {
        return AgentEvent.builder().type(Type.TOOL_RESULT).toolName(toolName).toolResult(result).agent(agent).build();
    }

    private static final int MAX_TOOL_RESULT_DISPLAY_CHARS = 16_000;

    public static AgentEvent toolResult(org.springframework.ai.tool.ToolCallback callback,
                                       String fullResult, String callId, String agent) {
        TrustedWorkflowDraftResult trusted = TrustedWorkflowDraftResult.fromInvocation(callback, fullResult, callId);
        String display = fullResult != null && fullResult.length() > MAX_TOOL_RESULT_DISPLAY_CHARS
                ? fullResult.substring(0, MAX_TOOL_RESULT_DISPLAY_CHARS) + "... (" + fullResult.length() + " chars total)" : fullResult;
        return AgentEvent.builder().type(Type.TOOL_RESULT).toolName(callback.getToolDefinition().name())
                .toolResult(display).agent(agent).callId(callId).workflowDraftResult(trusted).build();
    }

    public static AgentEvent toolCall(String toolName, String toolArgs, String agent, String callId) {
        return AgentEvent.builder().type(Type.TOOL_CALL).toolName(toolName).toolArgs(toolArgs)
                .agent(agent).callId(callId).build();
    }

    public static AgentEvent content(String text) {
        return AgentEvent.builder().type(Type.CONTENT).content(text).build();
    }

    public static AgentEvent awaitingInput(String waitKind, String waitRef, String callId) {
        return AgentEvent.builder().type(Type.AWAITING_INPUT).waitKind(waitKind).waitRef(waitRef)
                .callId(callId).build();
    }

    public static AgentEvent steerAdmitted(int iteration, Long sealedAssistantMessageId, String sealedContent,
                                           String sealedCreatedAt,
                                           List<com.easyshell.server.ai.model.vo.AiChatSegmentVO> sealedSegments,
                                           List<AdmittedSteer> admittedSteers) {
        return AgentEvent.builder()
                .type(Type.STEER_ADMITTED)
                .iteration(iteration)
                .messageId(sealedAssistantMessageId)
                .content(sealedContent)
                .sealedCreatedAt(sealedCreatedAt)
                .segments(sealedSegments == null || sealedSegments.isEmpty() ? null : List.copyOf(sealedSegments))
                .admittedSteers(admittedSteers == null || admittedSteers.isEmpty() ? null : List.copyOf(admittedSteers))
                .build();
    }

    public static AgentEvent steerApplied(Long messageId, String content, String role) {
        return AgentEvent.builder().type(Type.STEER_APPLIED).messageId(messageId)
                .content(content).messageRole(role).build();
    }

    public static AgentEvent done(String sessionId) {
        return AgentEvent.builder().type(Type.DONE).sessionId(sessionId).build();
    }

    public static AgentEvent error(String message) {
        return AgentEvent.builder().type(Type.ERROR).content(message).build();
    }

    public static AgentEvent failure(Failure code) {
        return AgentEvent.builder().type(Type.ERROR).errorCode(code).build();
    }

    public static AgentEvent approval(String taskId, String description, String scriptContent) {
        return AgentEvent.builder()
                .type(Type.APPROVAL)
                .content(description)
                .approvalData(Map.of(
                        "taskId", taskId,
                        "scriptContent", scriptContent != null ? scriptContent : "",
                        "description", description != null ? description : ""
                ))
                .build();
    }

    public static AgentEvent platformOperationConfirmation(Map<String, Object> data) {
        return AgentEvent.builder().type(Type.PLATFORM_OPERATION_CONFIRMATION)
                .platformOperationData(data).build();
    }

    public static AgentEvent iterationStart(int iteration) {
        return AgentEvent.builder().type(Type.ITERATION_START).iteration(iteration).build();
    }

    public static AgentEvent subtaskStarted(String taskId, String agentName, String description) {
        return AgentEvent.builder()
                .type(Type.SUBTASK_STARTED)
                .agent(agentName)
                .content(description)
                .metadata(Map.of("taskId", taskId))
                .build();
    }

    public static AgentEvent subtaskCompleted(String taskId, String result) {
        return AgentEvent.builder()
                .type(Type.SUBTASK_COMPLETED)
                .content(result != null && result.length() > 500 ? result.substring(0, 500) + "..." : result)
                .metadata(Map.of("taskId", taskId))
                .build();
    }

    public static AgentEvent memoryRetrieved(String memoryContext) {
        return AgentEvent.builder()
                .type(Type.MEMORY_RETRIEVED)
                .content(memoryContext)
                .build();
    }

    public static AgentEvent sopMatched(String sopTitle) {
        return AgentEvent.builder()
                .type(Type.SOP_MATCHED)
                .content(sopTitle)
                .build();
    }

    public static AgentEvent sopApplied(Long sopId) {
        return AgentEvent.builder()
                .type(Type.SOP_APPLIED)
                .content(sopId != null ? sopId.toString() : "")
                .build();
    }

}
