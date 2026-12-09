package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.extension.McpChatTools;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One place for executing a model turn's tool calls: repeated-call guard, success/failure
 * accounting and response shaping. Event names and persistence stay with the host loop.
 */
final class ToolDispatchLoop {

    record Suspension(String waitKind, String waitRef, AssistantMessage.ToolCall pendingCall,
                      String invocationId, List<AssistantMessage.ToolCall> remainingCalls) {
        Suspension(String waitKind, String waitRef, AssistantMessage.ToolCall pendingCall,
                   List<AssistantMessage.ToolCall> remainingCalls) {
            this(waitKind, waitRef, pendingCall, null, remainingCalls);
        }
    }

    record Batch(List<ToolResponseMessage.ToolResponse> responses, int iterationErrors, boolean stopped,
                 Suspension suspension) {
        Batch(List<ToolResponseMessage.ToolResponse> responses, int iterationErrors, boolean stopped) {
            this(responses, iterationErrors, stopped, null);
        }
    }

    interface Host {
        boolean cancelled();
        default String mcpRunId() { return null; }
        default String runId() { return mcpRunId(); }
        String newInvocationId();
        void beforeCall(AssistantMessage.ToolCall call, String invocationId);
        String execute(ToolCallback callback, String arguments, String invocationId) throws Exception;
        void afterSuccess(AssistantMessage.ToolCall call, ToolCallback callback, String invocationId,
                          String result, long elapsed);
        void afterFailure(AssistantMessage.ToolCall call, String invocationId, String error, long elapsed);
        void onUnknown(AssistantMessage.ToolCall call, String invocationId, String error);
        void onRepeatedStop(AssistantMessage.ToolCall call, String invocationId, String message);
        void onSuspended(AssistantMessage.ToolCall call, String invocationId, String waitKind, String waitRef);
        String unknownResponse(String toolName);
        String failureResponse(Exception failure);
    }

    private final RepeatedToolCallGuard repeatedCalls;
    private final AiChatQuestionService questions;
    private final AiChatContinuationService continuations;
    private final ShellInvocationService shellInvocations;

    ToolDispatchLoop(RepeatedToolCallGuard repeatedCalls, AiChatQuestionService questions) {
        this(repeatedCalls, questions, null);
    }

    ToolDispatchLoop(RepeatedToolCallGuard repeatedCalls, AiChatQuestionService questions,
                     AiChatContinuationService continuations) {
        this(repeatedCalls, questions, continuations, null);
    }

    ToolDispatchLoop(RepeatedToolCallGuard repeatedCalls, AiChatQuestionService questions,
                     AiChatContinuationService continuations, ShellInvocationService shellInvocations) {
        this.repeatedCalls = repeatedCalls;
        this.questions = questions;
        this.continuations = continuations;
        this.shellInvocations = shellInvocations;
    }

    Batch dispatch(List<AssistantMessage.ToolCall> toolCalls, Map<String, ToolCallback> toolMap,
                   AiToolContext context, Host host) {
        return dispatch(toolCalls, toolMap, context, host, false);
    }

    Batch dispatch(List<AssistantMessage.ToolCall> toolCalls, Map<String, ToolCallback> toolMap,
                   AiToolContext context, Host host, boolean allowSuspension) {
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        int errors = 0;
        for (int index = 0; index < toolCalls.size(); index++) {
            AssistantMessage.ToolCall call = toolCalls.get(index);
            if (host.cancelled()) break;
            ToolCallback callback = toolMap.get(call.name());
            String invocationId = host.newInvocationId();
            if (callback == null) {
                String error = host.unknownResponse(call.name());
                host.onUnknown(call, invocationId, error);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                errors++;
                continue;
            }
            host.beforeCall(call, invocationId);
            if (callback instanceof McpChatTools.Lookup lookup) {
                long started = System.currentTimeMillis();
                try {
                    String runId = host.mcpRunId();
                    if (!allowSuspension || runId == null || host.cancelled()) {
                        throw new BusinessException(409, "MCP_DURABLE_APPROVAL_REQUIRED");
                    }
                    String pendingId = lookup.requestApproval(call.arguments(), runId, call.id());
                    if (host.cancelled()) break;
                    host.onSuspended(call, invocationId, "QUESTION", pendingId);
                    return new Batch(responses, errors, false,
                            new Suspension("QUESTION", pendingId, call, invocationId,
                                    List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))));
                } catch (Exception failure) {
                    if (host.cancelled()) break;
                    String error = host.failureResponse(failure);
                    host.afterFailure(call, invocationId, error, System.currentTimeMillis() - started);
                    responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                    errors++;
                    continue;
                }
            }
            RepeatedToolCallGuard.Decision repeated = context == null
                    ? new RepeatedToolCallGuard.Decision(false, null)
                    : repeatedCalls.check(call.name(), call.arguments(), context, questions, allowSuspension);
            if (repeated.suspended()) {
                host.onSuspended(call, invocationId, repeated.waitKind(), repeated.waitRef());
                return new Batch(responses, errors, false,
                        new Suspension(repeated.waitKind(), repeated.waitRef(), call, invocationId,
                                List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))));
            }
            if (repeated.stop()) {
                host.onRepeatedStop(call, invocationId, repeated.message());
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), repeated.message()));
                return new Batch(responses, errors, true);
            }
            long started = System.currentTimeMillis();
            try {
                String result = host.execute(callback, call.arguments(), invocationId);
                if (host.cancelled()) break;
                String pendingId = allowSuspension && questions != null
                        ? questions.waitingQuestionId(context, call.name(), result) : null;
                if (pendingId != null) {
                    host.onSuspended(call, invocationId, "QUESTION", pendingId);
                    return new Batch(responses, errors, false,
                            new Suspension("QUESTION", pendingId, call, invocationId,
                                    List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))));
                }
                String pendingTaskId = allowSuspension && continuations != null
                        ? waitingDispatchId(context, host.runId(), call.name(), result, invocationId) : null;
                if (pendingTaskId != null) {
                    host.onSuspended(call, invocationId, "RISK_CONFIRMATION", pendingTaskId);
                    return new Batch(responses, errors, false,
                            new Suspension("RISK_CONFIRMATION", pendingTaskId, call, invocationId,
                                    List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))));
                }
                host.afterSuccess(call, callback, invocationId, result,
                        System.currentTimeMillis() - started);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        result == null ? "" : result));
                errors = 0;
            } catch (DelegationWaitException wait) {
                if (host.cancelled()) break;
                if (allowSuspension) {
                    String waitRef = "child:" + wait.childContinuationId();
                    host.onSuspended(call, invocationId, "QUESTION", waitRef);
                    return new Batch(responses, errors, false,
                            new Suspension("QUESTION", waitRef, call, invocationId,
                                    List.copyOf(toolCalls.subList(index + 1, toolCalls.size()))));
                }
                throw wait;
            } catch (Exception failure) {
                if (host.cancelled()) break;
                String error = host.failureResponse(failure);
                host.afterFailure(call, invocationId, error, System.currentTimeMillis() - started);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), error));
                errors++;
            }
        }
        return new Batch(responses, errors, false);
    }

    String waitingDispatchId(AiToolContext context, String runId, String toolName, String result, String invocationId) {
        if (continuations == null) return null;
        if (shellInvocations == null || context == null || runId == null) {
            return continuations.waitingDispatchId(context, toolName, result);
        }
        if (!ShellInvocationService.isShellTool(toolName)) return null;
        // The trusted intent remains attached if a Task Center decision wins the race to suspend.
        return shellInvocations.approvalTaskId(context, invocationId);
    }
}
