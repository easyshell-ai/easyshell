package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager.Decision;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One exact-intent confirmation path for platform mutations that are not shell dispatch.
 * The gate only authorizes the intent; the tool owns validation and execution.
 */
@Component
public class PlatformOperationGate {
    private final PlatformOperationConfirmationManager confirmations;

    public PlatformOperationGate(PlatformOperationConfirmationManager confirmations) {
        this.confirmations = confirmations;
    }

    public String blockedReason(OrchestrationRun run) {
        if (run == null) return stop(Status.REJECTED, "PLATFORM_RUN_REQUIRED", "错误：平台操作只能在有效 AI 对话中发起。");
        if (run.isCancelled()) return cancelled();
        if (run.executionMode() != ChatExecutionMode.BUILD)
            return stop(Status.REJECTED, "PLATFORM_PLAN_MODE", "错误：Plan 模式只允许查询和准备，不能执行平台变更。");
        if (run.sessionId() == null || run.sessionId().isBlank())
            return stop(Status.REJECTED, "PLATFORM_SESSION_REQUIRED", "错误：当前对话身份不可用，操作已拒绝。");
        if (!run.hasEventEmitter()) return stop(Status.REJECTED, "PLATFORM_CONFIRMATION_UNAVAILABLE", "错误：当前对话无法显示确认卡，操作未执行。");
        if (confirmations == null) return stop(Status.REJECTED, "PLATFORM_CONFIRMATION_UNAVAILABLE", "错误：平台操作确认不可用。");
        return null;
    }

    public String request(OrchestrationRun run, Long actorId, Map<String, Object> intent,
                          String target,
                          Map<String, Object> display, Supplier<String> apply) {
        return requestUntil(run, actorId, intent, target, display, null, apply);
    }

    public Instant newConfirmationDeadline() {
        return confirmations.newDeadline();
    }

    public String requestUntil(OrchestrationRun run, Long actorId, Map<String, Object> intent,
                               String target, Map<String, Object> display,
                               Instant expiresAt, Supplier<String> apply) {
        String blocked = blockedReason(run);
        if (blocked != null) return blocked;
        String session = run.sessionId();
        var invocation = ServerToolInvocation.current();
        if (invocation != null && invocation.context() != null && (!invocation.context().userId().equals(actorId)
                || !invocation.context().sessionId().equals(session)
                || invocation.context().executionMode() != run.executionMode())) {
            return stop(Status.REJECTED, "PLATFORM_CONTEXT_CHANGED", "错误：当前对话身份不可用，操作已拒绝。");
        }
        if (expiresAt != null && !Instant.now().isBefore(expiresAt)) return expired();
        var pending = expiresAt == null ? confirmations.register(session, actorId, intent)
                : confirmations.register(session, actorId, intent, expiresAt);
        var boundIntent = new LinkedHashMap<>(pending.intent());
        boundIntent.put("operationId", pending.id());
        var cancelHook = run.onCancel(() -> confirmations.cancel(pending.id()));
        try {
            run.registerPlatformConfirmation(pending.id(), boundIntent);
        } catch (RuntimeException refused) {
            confirmations.cancel(pending.id());
            close(cancelHook);
            return run.isCancelled() ? cancelled()
                    : stop(Status.REJECTED, "PLATFORM_RUN_CLOSED", "错误：当前对话已结束，平台操作未执行。");
        }
        try {
            var data = new LinkedHashMap<>(pending.intent());
            if (display != null) data.putAll(display);
            data.put("operationId", pending.id());
            data.put("target", target);
            boolean emitted;
            try {
                emitted = run.emit(AgentEvent.platformOperationConfirmation(Map.copyOf(data)));
            } catch (RuntimeException unavailable) {
                emitted = false;
            }
            if (!emitted) {
                return run.isCancelled() ? cancelled()
                        : stop(Status.FAILED, "PLATFORM_CONFIRMATION_UNAVAILABLE", "错误：无法显示平台操作确认卡，操作未执行。");
            }
            Decision decision;
            try {
                decision = pending.decision().get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return stop(Status.CANCELLED, "PLATFORM_CONFIRMATION_INTERRUPTED", "平台操作等待确认已中断，不会执行。");
            } catch (java.util.concurrent.ExecutionException failed) {
                return stop(Status.FAILED, "PLATFORM_CONFIRMATION_FAILED", "平台操作确认失败，不会执行。");
            }
            if (decision == Decision.DECLINED)
                return stop(Status.REJECTED, "PLATFORM_CONFIRMATION_DECLINED", "平台操作已取消或确认已失效，不会执行。");
            if (decision == Decision.EXPIRED) return expired();
            if (decision == Decision.CANCELLED) return cancelled();
            synchronized (run) {
                if (run.isCancelled() || Thread.currentThread().isInterrupted()) return cancelled();
                if (decision != Decision.APPROVED || !boundIntent.equals(run.consumePlatformConfirmation(pending.id()))
                        || !pending.sessionId().equals(run.sessionId()) || !run.hasEventEmitter()
                        || run.executionMode() != ChatExecutionMode.BUILD) {
                    return stop(Status.REJECTED, "PLATFORM_CONTEXT_CHANGED", "PLATFORM_CONTEXT_CHANGED");
                }
                if (!Instant.now().isBefore(pending.expiresAt())) return expired();
                ServerToolInvocation.admitted();
            }
            // Only the producer can attest to the effect. An opaque response leaves it unknown.
            return apply.get();
        } finally {
            confirmations.cancel(pending.id());
            run.removePlatformConfirmation(pending.id());
            close(cancelHook);
        }
    }

    private static String cancelled() {
        return stop(Status.CANCELLED, "PLATFORM_CONFIRMATION_CANCELLED", "对话已取消，平台操作未执行。");
    }

    private static String expired() {
        return stop(Status.TIMED_OUT, "PLATFORM_CONFIRMATION_EXPIRED", "平台操作确认已超时，不会执行。");
    }

    private static String stop(Status status, String code, String response) {
        ServerToolInvocation.report(status, code);
        return response;
    }

    private static void close(AutoCloseable hook) {
        try {
            hook.close();
        } catch (Exception ignored) {
            // Removing an already-unregistered cancellation hook is harmless.
        }
    }
}
