package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.action.BusinessFormTools.Preparation;
import com.easyshell.server.ai.capability.CapabilityRegistry;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Execute a frozen model batch only up to its first durable wait. */
final class ToolDispatchLoop {
    // Each terminal form creates a durable editor, with independent proof and receipt checks.
    static final int MAX_FORM_BATCH = 8;

    record Suspension(String waitKind, String waitRef, AssistantMessage.ToolCall pendingCall,
                      String invocationId, List<AssistantMessage.ToolCall> remainingCalls) {
        Suspension(String waitKind, String waitRef, AssistantMessage.ToolCall pendingCall,
                   List<AssistantMessage.ToolCall> remainingCalls) {
            this(waitKind, waitRef, pendingCall, null, remainingCalls);
        }
    }

    record Batch(List<ToolResponseMessage.ToolResponse> responses, Suspension suspension, List<Preparation> preparations) {
        Batch { preparations = List.copyOf(preparations); }
    }

    /** Return only trusted outcome codes. Exception messages may contain private callback data. */
    static String failureResponse(ToolOutcome outcome, Exception failure, boolean read, boolean generation) {
        if (generation && outcome != null && outcome.status() == ToolOutcome.Status.REJECTED
                && "FINDING_GENERATION_SCOPE_UNAVAILABLE".equals(outcome.code())) {
            return "{\"status\":\"REJECTED\",\"executed\":false,\"retryable\":false}";
        }
        if (outcome != null && outcome.status() != ToolOutcome.Status.UNKNOWN
                && (!read || outcome.status() == ToolOutcome.Status.REJECTED)) {
            return "{\"status\":\"" + outcome.status() + "\",\"code\":\"" + outcome.code() + "\",\"retryable\":false}";
        }
        if (!read) {
            return "{\"status\":\"OUTCOME_UNKNOWN\",\"retryable\":false,"
                    + "\"message\":\"Verify the outcome. Do not repeat this action.\"}";
        }
        Throwable cause = failure instanceof org.springframework.ai.tool.execution.ToolExecutionException
                ? failure.getCause() : failure;
        if (cause instanceof BusinessException denied && (denied.getCode() == 401 || denied.getCode() == 403)) {
            return "{\"status\":\"REJECTED\",\"retryable\":false}";
        }
        return "{\"status\":\"FAILED\",\"retryable\":true}";
    }

    interface Host {
        boolean cancelled();
        String runId();
        String newInvocationId();
        boolean permits(AssistantMessage.ToolCall call, ToolCallback callback);
        void beforeCall(AssistantMessage.ToolCall call, String invocationId);
        String execute(ToolCallback callback, AssistantMessage.ToolCall call, String invocationId) throws Exception;
        void afterReturn(AssistantMessage.ToolCall call, ToolCallback callback, String invocationId,
                          String result, long elapsed);
        void afterFailure(AssistantMessage.ToolCall call, String invocationId, String error, long elapsed);
        void onUnknown(AssistantMessage.ToolCall call, String invocationId, String error);
        String unknownResponse(String toolName);
        String failureResponse(AssistantMessage.ToolCall call, Exception failure);
    }

    private final AiChatQuestionService questions;
    private final ShellInvocationService shellInvocations;

    ToolDispatchLoop(AiChatQuestionService questions, ShellInvocationService shellInvocations) {
        this.questions = questions;
        this.shellInvocations = shellInvocations;
    }

    Batch dispatch(List<AssistantMessage.ToolCall> toolCalls, Map<String, ToolCallback> toolMap,
                   AiToolContext context, Host host) {
        return dispatch(toolCalls, toolMap, context, host, false);
    }

    Batch dispatch(List<AssistantMessage.ToolCall> toolCalls, Map<String, ToolCallback> toolMap,
                   AiToolContext context, Host host, boolean allowSuspension) {
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        List<Preparation> preparations = new ArrayList<>();
        if (toolCalls.size() > MAX_FORM_BATCH
                && toolCalls.stream().anyMatch(call -> toolMap.get(call.name()) instanceof Preparation)) {
            String error = "{\"status\":\"FORM_BATCH_TOO_LARGE\",\"executed\":false,\"limit\":" + MAX_FORM_BATCH + "}";
            for (var call : toolCalls) {
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
            }
            return new Batch(responses, null, preparations);
        }
        for (int index = 0; index < toolCalls.size(); index++) {
            AssistantMessage.ToolCall call = toolCalls.get(index);
            if (host.cancelled()) break;
            ToolCallback callback = toolMap.get(call.name());
            String invocationId = host.newInvocationId();
            if (SkillScriptTools.NAME.equals(call.name()) || callback instanceof SkillScriptTools.Run) {
                if (!(callback instanceof SkillScriptTools.Run) || !SkillScriptTools.NAME.equals(call.name())
                        || !call.name().equals(callback.getToolDefinition().name()) || !allowSuspension || questions == null
                        || context == null || context.executionMode() != ChatExecutionMode.BUILD
                        || !(context.scope() instanceof AiToolContext.Global) || !ChatSessionLinks.NONE.equals(context.links())
                        || host.runId() == null || host.runId().isBlank() || invocationId == null || invocationId.isBlank()
                        || call.id() == null || call.id().isBlank()) callback = null;
            }
            if (callback == null || callback instanceof CapabilityRegistry.Denial) {
                String error = callback == null ? host.unknownResponse(call.name()) : callback.call(call.arguments());
                host.onUnknown(call, invocationId, error);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                continue;
            }
            if (!host.permits(call, callback)) {
                String blocked = "{\"status\":\"NOT_EXECUTED\",\"code\":\"RECONCILIATION_REQUIRED\","
                        + "\"executed\":false,\"retryable\":false}";
                host.onUnknown(call, invocationId, blocked);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), blocked));
                continue;
            }
            host.beforeCall(call, invocationId);
            if (callback instanceof SkillScriptTools.Run script) {
                if (host.cancelled()) break;
                long started = System.currentTimeMillis();
                String pendingId;
                try {
                    pendingId = script.requestApproval(call.arguments(), host.runId(), call.id(), invocationId);
                } catch (BusinessException rejected) {
                    if (host.cancelled()) break;
                    String error = "{\"status\":\"REJECTED\",\"executed\":false,\"retryable\":false}";
                    host.afterFailure(call, invocationId, error, System.currentTimeMillis() - started);
                    responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                    continue;
                }
                // An uncertain commit cannot safely advance to the next effect.
                if (pendingId == null || pendingId.isBlank()) throw new IllegalStateException("Missing Skill approval");
                if (host.cancelled()) break;
                return new Batch(responses, new Suspension("QUESTION", pendingId, call, invocationId,
                        List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))), preparations);
            }
            if (callback instanceof Preparation offer) {
                // Count assembled positions, including any unbound or rejected siblings.
                var preparation = offer.atStep(index + 1);
                preparations.add(preparation);
                callback = preparation;
            }
            if (callback instanceof McpChatTools.Lookup lookup) {
                long started = System.currentTimeMillis();
                try {
                    String runId = host.runId();
                    if (!allowSuspension || runId == null || host.cancelled()) {
                        throw new BusinessException(409, "MCP_DURABLE_APPROVAL_REQUIRED");
                    }
                    String pendingId = lookup.requestApproval(call.arguments(), runId, call.id());
                    if (host.cancelled()) break;
                    return new Batch(responses,
                            new Suspension("QUESTION", pendingId, call, invocationId,
                                    List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))), preparations);
                } catch (Exception failure) {
                    if (host.cancelled()) break;
                    String error = host.failureResponse(call, failure);
                    host.afterFailure(call, invocationId, error, System.currentTimeMillis() - started);
                    responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                    continue;
                }
            }
            long started = System.currentTimeMillis();
            String result = null;
            Exception failure = null;
            try {
                result = host.execute(callback, call, invocationId);
            } catch (Exception error) {
                failure = error;
            }
            if (host.cancelled()) break;
            if ("askUser".equals(call.name())) {
                // A thrown callback can still have committed its private question. Never offer a retry
                // or advance this batch without a verified suspension.
                if (failure != null) throw new IllegalStateException("Question creation failed", failure);
                String pendingId = allowSuspension && questions != null
                        ? questions.waitingQuestionId(context, call.name(), result) : null;
                if (pendingId == null) throw new IllegalStateException("Unverified pending question");
                return new Batch(responses, new Suspension("QUESTION", pendingId, call, invocationId,
                        List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))), preparations);
            }
            if (allowSuspension && shellInvocations != null && ShellInvocationService.isShellTool(call.name())) {
                String task = shellInvocations.approvalTaskId(context, host.runId(), invocationId, call.name());
                if (task != null) {
                    return new Batch(responses, new Suspension("RISK_CONFIRMATION", task, call, invocationId,
                            List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))), preparations);
                }
            }
            if (failure != null) {
                String error = host.failureResponse(call, failure);
                host.afterFailure(call, invocationId, error, System.currentTimeMillis() - started);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                continue;
            }
            host.afterReturn(call, callback, invocationId, result,
                    System.currentTimeMillis() - started);
            responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                    result == null ? "" : result));
        }
        return new Batch(responses, null, preparations);
    }
}
