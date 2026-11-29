package com.easyshell.server.ai.agent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component
public class GetTaskResultTool {

    private final BackgroundTaskManager backgroundTaskManager;
    private final Long currentUserId;
    private com.easyshell.server.ai.service.AiDelegatedSessionService delegatedSessions;
    private com.easyshell.server.ai.tool.scope.AiToolContext context;

    @org.springframework.beans.factory.annotation.Autowired
    public void setDelegatedSessions(com.easyshell.server.ai.service.AiDelegatedSessionService service) {
        delegatedSessions = service;
    }

    public GetTaskResultTool forContext(com.easyshell.server.ai.tool.scope.AiToolContext context) {
        var scoped = forUser(context.userId(), context.sourceIp());
        scoped.context = context;
        return scoped;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public GetTaskResultTool(BackgroundTaskManager backgroundTaskManager) {
        this(backgroundTaskManager, null);
    }

    private GetTaskResultTool(BackgroundTaskManager backgroundTaskManager, Long currentUserId) {
        this.backgroundTaskManager = backgroundTaskManager;
        this.currentUserId = currentUserId;
    }

    public GetTaskResultTool forUser(Long userId, String sourceIp) {
        var scoped = new GetTaskResultTool(backgroundTaskManager, userId);
        scoped.delegatedSessions = delegatedSessions;
        return scoped;
    }


    /** Track poll attempts per taskId for exponential backoff: 5s, 10s, 20s, 40s... cap at 60s */
    private final ConcurrentHashMap<String, AtomicInteger> pollCounts = new ConcurrentHashMap<>();

    private static final long BASE_DELAY_MS = 5_000L;
    private static final long MAX_DELAY_MS = 60_000L;

    @Tool(description = "读取 delegateTask 返回的 runId 对应的持久子任务状态与结果，仅允许当前父会话的直接子任务；不会重新执行。运行中可稍后查询，UNKNOWN/中断不能自动重派。")
    public String getTaskResult(
            @ToolParam(description = "delegateTask 返回的 runId（旧内存任务兼容 taskId）") String taskId) {

        if (currentUserId == null || currentUserId <= 0 || taskId == null) return "错误：无法确定当前用户身份或任务。";
        if (delegatedSessions != null) {
            if (context == null) return "错误：缺少父会话上下文，已拒绝读取委派结果。";
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                        delegatedSessions.result(context, taskId));
            } catch (Exception error) {
                // Do not disclose another parent's result, identifiers or provider diagnostics.
                return "错误：无法读取当前父会话的子任务结果，请核对 runId 或查看子会话状态。";
            }
        }
        log.info("GetTaskResult invoked: taskId={}", taskId);

        BackgroundTask task = backgroundTaskManager.getTask(taskId, currentUserId);
        if (task == null) {
            pollCounts.remove(taskId);
            return "错误: 未找到任务ID '" + taskId + "'";
        }

        String status = task.getStatus();

        // Exponential backoff for running/pending tasks
        if ("running".equals(status) || "pending".equals(status)) {
            AtomicInteger counter = pollCounts.computeIfAbsent(taskId, k -> new AtomicInteger(0));
            int attempt = counter.incrementAndGet();
            long delayMs = Math.min(BASE_DELAY_MS * (1L << (attempt - 1)), MAX_DELAY_MS);
            log.info("Task {} still {}, backoff attempt={}, delay={}ms", taskId, status, attempt, delayMs);
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Backoff sleep interrupted for task {}", taskId);
            }
        } else {
            // Task completed/failed — clean up tracking
            pollCounts.remove(taskId);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("任务ID: ").append(task.getTaskId()).append("\n");
        sb.append("Agent: ").append(task.getAgentName()).append("\n");
        sb.append("状态: ").append(task.getStatus()).append("\n");

        switch (task.getStatus()) {
            case "completed" -> {
                sb.append("完成时间: ").append(task.getCompletedAt()).append("\n");
                sb.append("结果:\n").append(task.getResult());
            }
            case "failed" -> {
                sb.append("完成时间: ").append(task.getCompletedAt()).append("\n");
                sb.append("错误: ").append(task.getError());
            }
            case "running" -> sb.append("任务正在执行中，请稍后再查询。");
            case "pending" -> sb.append("任务等待执行中，请稍后再查询。");
        }

        return sb.toString();
    }
}
