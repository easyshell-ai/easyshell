package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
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
        if (run == null) return "错误：平台操作只能在有效 AI 对话中发起。";
        if (run.executionMode() == ChatExecutionMode.PLAN)
            return "错误：Plan 模式只允许查询和准备，不能执行平台变更。";
        if (run.sessionId() == null || run.sessionId().isBlank())
            return "错误：当前对话身份不可用，操作已拒绝。";
        if (!run.hasEventEmitter()) return "错误：当前对话无法显示确认卡，操作未执行。";
        if (confirmations == null) return "错误：平台操作确认不可用。";
        return null;
    }

    public String request(OrchestrationRun run, Long actorId, Map<String, Object> intent,
                          String title, String risk, String target,
                          Map<String, Object> display, Supplier<String> apply) {
        return requestUntil(run, actorId, intent, title, risk, target, display, null, apply);
    }

    public Instant newConfirmationDeadline() {
        return confirmations.newDeadline();
    }

    public String requestUntil(OrchestrationRun run, Long actorId, Map<String, Object> intent,
                               String title, String risk, String target, Map<String, Object> display,
                               Instant expiresAt, Supplier<String> apply) {
        String blocked = blockedReason(run);
        if (blocked != null) return blocked;
        var pending = expiresAt == null ? confirmations.register(run.sessionId(), actorId, intent)
                : confirmations.register(run.sessionId(), actorId, intent, expiresAt);
        var boundIntent = new LinkedHashMap<>(intent);
        boundIntent.put("operationId", pending.id());
        var cancelHook = run.onCancel(() -> confirmations.cancel(pending.id()));
        try {
            run.registerPlatformConfirmation(pending.id(), boundIntent);
        } catch (RuntimeException refused) {
            confirmations.cancel(pending.id());
            close(cancelHook);
            return "错误：当前对话已结束，平台操作未执行。";
        }
        try {
            var data = new LinkedHashMap<String, Object>(intent);
            if (display != null) data.putAll(display);
            data.put("operationId", pending.id());
            data.put("title", title);
            data.put("risk", risk);
            data.put("target", target);
            if (!run.emit(AgentEvent.platformOperationConfirmation(Map.copyOf(data)))) {
                return "错误：无法显示平台操作确认卡，操作未执行。";
            }
            Boolean accepted = pending.decision().get();
            var exact = run.consumePlatformConfirmation(pending.id());
            if (!Boolean.TRUE.equals(accepted) || exact == null)
                return "平台操作已取消或确认已失效，不会执行。";
            if (run.isCancelled()) return "对话已取消，平台操作未执行。";
            return apply.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "平台操作等待确认已中断，不会执行。";
        } catch (java.util.concurrent.ExecutionException failed) {
            return failed.getCause() instanceof java.util.concurrent.TimeoutException
                    ? "平台操作确认已超时，不会执行。" : "平台操作确认失败，不会执行。";
        } finally {
            confirmations.cancel(pending.id());
            run.removePlatformConfirmation(pending.id());
            close(cancelHook);
        }
    }

    private static void close(AutoCloseable hook) {
        try {
            hook.close();
        } catch (Exception ignored) {
            // Removing an already-unregistered cancellation hook is harmless.
        }
    }
}
