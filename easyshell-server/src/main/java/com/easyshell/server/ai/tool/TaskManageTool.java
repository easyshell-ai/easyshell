package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.HostAclService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Component
public class TaskManageTool {

    private final TaskService taskService;
    private final AgentRepository agentRepository;
    private final SystemConfigRepository systemConfigRepository;
    private final TaskTargetSnapshotRepository targetSnapshots;
    private final HostAclService hostAclService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;

    private final Long currentUserId;
    private final String currentSourceIp;
    private final String currentSessionId;

    public TaskManageTool(TaskService taskService, AgentRepository agentRepository, SystemConfigRepository systemConfigRepository) {
        this(taskService, agentRepository, systemConfigRepository, null, null, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TaskManageTool(TaskService taskService, AgentRepository agentRepository, SystemConfigRepository systemConfigRepository,
                          TaskTargetSnapshotRepository targetSnapshots, HostAclService hostAclService) {
        this(taskService, agentRepository, systemConfigRepository, targetSnapshots, hostAclService, null, null, null);
    }

    private TaskManageTool(TaskService taskService, AgentRepository agentRepository, SystemConfigRepository systemConfigRepository,
                           TaskTargetSnapshotRepository targetSnapshots, HostAclService hostAclService,
                           Long userId, String sourceIp, String sessionId) {
        this.taskService = taskService;
        this.agentRepository = agentRepository;
        this.systemConfigRepository = systemConfigRepository;
        this.targetSnapshots = targetSnapshots;
        this.hostAclService = hostAclService;
        this.currentUserId = userId;
        this.currentSourceIp = sourceIp;
        this.currentSessionId = sessionId;
    }

    public TaskManageTool forUser(Long userId, String sourceIp) {
        var bound = new TaskManageTool(taskService, agentRepository, systemConfigRepository, targetSnapshots,
                hostAclService, userId, sourceIp, null);
        bound.users = users;
        return bound;
    }

    public TaskManageTool forContext(AiToolContext context) {
        if (context == null) return this;
        var bound = new TaskManageTool(taskService, agentRepository, systemConfigRepository, targetSnapshots,
                hostAclService, context.userId(), context.sourceIp(), context.sessionId());
        bound.users = users;
        return bound;
    }

    private static final int DEFAULT_MAX_OUTPUT_LINES = 200;
    private static final int RECENT_TASK_LIMIT = 20;
    private static final int MAX_OUTPUT_CHARS_PER_JOB = 16_000;
    private static final long[] POLL_INTERVALS_MS = {500L, 1_000L, 1_000L, 2_000L, 2_000L, 3_000L};
    private static final long MIN_AUTO_WAIT_MS = 60_000L;
    private static final long DEFAULT_AUTO_WAIT_MS = 615_000L;
    private static final long MAX_AUTO_WAIT_MS = 900_000L;
    private static final long WAIT_GRACE_MS = 15_000L;
    private long configuredMaxWaitMs = -1L;
    private long[] pollIntervalsMs = POLL_INTERVALS_MS;

    void configurePollingForTest(long maxWaitMs, long... pollIntervalsMs) {
        this.configuredMaxWaitMs = maxWaitMs;
        this.pollIntervalsMs = pollIntervalsMs.length > 0 ? pollIntervalsMs : POLL_INTERVALS_MS;
    }

    long resolveWaitBudgetMs(Task task) {
        if (configuredMaxWaitMs >= 0) {
            return configuredMaxWaitMs;
        }
        Integer timeoutSec = task == null ? null : task.getTimeoutSeconds();
        if (timeoutSec == null || timeoutSec <= 0) {
            return DEFAULT_AUTO_WAIT_MS;
        }
        long desired = timeoutSec * 1_000L + WAIT_GRACE_MS;
        return Math.max(MIN_AUTO_WAIT_MS, Math.min(MAX_AUTO_WAIT_MS, desired));
    }

    @Tool(description = "查询最近的任务列表，包括任务名称、状态、创建时间等信息")
    public String listRecentTasks() {
        if (currentUserId == null || currentUserId <= 0) {
            return "错误：无法确定当前用户身份，已拒绝查询。";
        }
        // The former /task/list contract filtered by owner. Under Lite, active accounts can read the global task list.
        Page<Task> tasks;
        try {
            users.requireActive(currentUserId);
            tasks = taskService.listTasks(null, PageRequest.of(0, RECENT_TASK_LIMIT));
        } catch (Exception e) {
            return "查询任务列表失败";
        }
        if (tasks.isEmpty()) {
            return "当前没有任何任务记录";
        }

        StringBuilder sb = new StringBuilder("最近任务列表:\n");
        for (Task t : tasks) {
            sb.append(String.format("- [%s] %s | 状态: %s | 创建: %s\n",
                    t.getId(),
                    t.getName(),
                    formatTaskStatus(t.getStatus()),
                    StorageTime.iso(t.getCreatedAt())));
        }
        if (tasks.hasNext()) {
            sb.append("...(共 ").append(tasks.getTotalElements()).append(" 条，仅显示最近 ")
                    .append(RECENT_TASK_LIMIT).append(" 条)\n");
        }
        return sb.toString();
    }

    @Tool(description = "查询指定任务的详细信息，包括任务下发到各主机的执行结果和输出。如果任务仍在执行中，工具会自动等待任务执行完成（最长等待任务超时时间，上限 15 分钟）后一次性返回最终输出，无需反复轮询。")
    public String getTaskDetail(@ToolParam(description = "任务 ID") String taskId) {
        try {
            if (currentUserId == null || currentUserId <= 0) {
                return "错误：无法确定当前用户身份，已拒绝查询。";
            }
            users.requireActive(currentUserId);
            TaskDetailVO detail = taskService.getTaskDetail(taskId);
            Task task = detail.getTask();

            // Match GET /task/{taskId}: require an active account and an existing task.
            if (!canViewTask(task)) return "错误：无权查看该任务。";

            // Wait until in-flight tasks reach a terminal status (bounded by task timeout + grace)
            // so the LLM does not burn repeated tool-call turns polling the same running task.
            long waitBudgetMs = resolveWaitBudgetMs(task);
            if (isInFlightStatus(task.getStatus()) && waitBudgetMs > 0) {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(waitBudgetMs);
                int pollIndex = 0;
                while (isInFlightStatus(task.getStatus())) {
                    if (Thread.currentThread().isInterrupted()) {
                        log.warn("Task detail wait cancelled for task {}", taskId);
                        break;
                    }
                    long remainingMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remainingMs <= 0) break;
                    long stepMs = pollIntervalsMs[Math.min(pollIndex++, pollIntervalsMs.length - 1)];
                    long sleepMs = Math.min(stepMs, remainingMs);
                    if (sleepMs > 0) {
                        try {
                            Thread.sleep(sleepMs);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            log.warn("Task detail wait interrupted for task {}", taskId);
                            break;
                        }
                    }
                    users.requireActive(currentUserId);
                    detail = taskService.getTaskDetail(taskId);
                    task = detail.getTask();
                    if (!canViewTask(task)) return "错误：无权查看该任务。";
                }
            }

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("任务: %s\nID: %s\n状态: %s\n创建时间: %s\n\n",
                    task.getName(), task.getId(),
                    formatTaskStatus(task.getStatus()),
                    StorageTime.iso(task.getCreatedAt())));

            List<Job> jobs = detail.getJobs();
            if (jobs != null && !jobs.isEmpty()) {
                sb.append("执行结果:\n");
                int maxLines = getConfigMaxOutputLines();
                for (Job job : jobs) {
                    sb.append(String.format("  Agent %s: 状态=%s, 退出码=%s\n",
                            job.getAgentId(),
                            formatJobStatus(job.getStatus()),
                            job.getExitCode()));
                    if (job.getOutput() != null && !job.getOutput().isBlank()) {
                        String output = tailOutput(job.getOutput(), maxLines, MAX_OUTPUT_CHARS_PER_JOB);
                        sb.append("    输出:\n").append(output).append("\n");
                    }
                }
            } else {
                sb.append("暂无执行结果\n");
            }
            return sb.toString();
        } catch (Exception e) {
            return "查询任务详情失败";
        }
    }

    private static boolean isInFlightStatus(Integer status) {
        return status != null && (status == 0 || status == 1);
    }

    private boolean canViewTask(Task task) {
        try {
            users.requireActive(currentUserId);
            return task != null;
        } catch (Exception e) {
            return false;
        }
    }


    @Tool(description = "创建并下发一个新的脚本执行任务到指定主机。脚本命中中/高风险时会创建待本人确认记录而不是立即执行；封禁命令直接拒绝。")
    public String createTask(
            @ToolParam(description = "脚本内容") String scriptContent,
            @ToolParam(description = "目标主机 ID 列表，用逗号分隔。必须是真实存在的主机 Agent ID，如果上下文中用户已指定目标主机则直接使用其 ID，否则请先调用 listHosts 工具获取可用主机列表及其 ID，不要猜测或编造 ID") String agentIds,
            @ToolParam(description = "任务名称") String name,
            @ToolParam(description = "超时秒数，默认 3600") int timeoutSeconds) {
        try {
            if (currentUserId == null || currentUserId <= 0) {
                return "错误：无法确定当前用户身份，已拒绝创建任务。";
            }
            users.requireActive(currentUserId);
            List<String> agentIdList = List.of(agentIds.split(",")).stream()
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();
            if (agentIdList.isEmpty()) {
                return "错误：未指定目标主机。请先调用 listHosts 工具获取可用主机列表。";
            }
            List<String> invalidIds = agentIdList.stream()
                    .filter(id -> !agentRepository.existsById(id))
                    .toList();
            if (!invalidIds.isEmpty()) {
                return "错误：以下主机 ID 不存在: " + String.join(", ", invalidIds) + "。请调用 listHosts 工具获取正确的主机 ID。";
            }

            TaskCreateRequest request = new TaskCreateRequest();
            request.setName(name);
            request.setScriptContent(scriptContent);
            request.setAgentIds(agentIdList);
            request.setTimeoutSeconds(timeoutSeconds > 0 ? timeoutSeconds : 3600);

            var invocation = com.easyshell.server.ai.tool.scope.ServerToolInvocation.current();
            boolean trackedChatCall = invocation != null && invocation.context() != null && currentSessionId != null;
            String sourceIp = currentSourceIp == null || currentSourceIp.isBlank() ? "ai-chat" : currentSourceIp;
            Task task = trackedChatCall
                    ? taskService.createAndDispatch(request, currentUserId,
                            DispatchSource.chatSession(currentSessionId, sourceIp), null)
                    : taskService.createAndDispatch(request, currentUserId);
            return String.format("任务创建成功！任务ID: %s, 名称: %s, 目标主机数: %d",
                    task.getId(), task.getName(), request.getAgentIds().size());
        } catch (BusinessException blocked) {
            if (blocked.getCode() != 449) return "创建任务失败: " + blocked.getMessage();
            if (blocked.getMessage() != null && (blocked.getMessage().contains("blocked")
                    || blocked.getMessage().contains("封禁"))) {
                return "任务被拒绝：脚本命中封禁规则，不能通过确认解除。";
            }
            try {
                String sourceIp = currentSourceIp == null || currentSourceIp.isBlank() ? "ai-chat" : currentSourceIp;
                Task pending = currentSessionId == null || currentSessionId.isBlank()
                        ? taskService.submitForConfirmation(requestForConfirmation(agentIds, scriptContent, name, timeoutSeconds),
                            currentUserId, "ai-chat", sourceIp)
                        : taskService.submitForConfirmation(requestForConfirmation(agentIds, scriptContent, name, timeoutSeconds),
                            currentUserId, "ai-chat", sourceIp,
                            DispatchSource.chatSession(currentSessionId, sourceIp), null);
                return "脚本需要人工确认，已生成待确认记录。任务ID: " + pending.getId()
                        + "\n请在聊天输入框上方的确认卡或任务中心由本人确认；确认后不会重复创建任务。";
            } catch (BusinessException rejected) {
                return "任务未创建：" + rejected.getMessage();
            }
        } catch (Exception e) {
            return "创建任务失败: " + e.getMessage();
        }
    }

    private TaskCreateRequest requestForConfirmation(String agentIds, String scriptContent,
                                                      String name, int timeoutSeconds) {
        List<String> agentIdList = List.of(agentIds.split(",")).stream()
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        TaskCreateRequest request = new TaskCreateRequest();
        request.setName(name);
        request.setScriptContent(scriptContent);
        request.setAgentIds(agentIdList);
        request.setTimeoutSeconds(timeoutSeconds > 0 ? timeoutSeconds : 3600);
        return request;
    }

    private String formatTaskStatus(Integer status) {
        if (status == null) return "未知";
        return switch (status) {
            case 0 -> "待执行";
            case 1 -> "执行中";
            case 2 -> "已完成";
            case 3 -> "部分成功";
            case 4 -> "失败";
            case 5 -> "已取消";
            case 6 -> "待确认";
            case 7 -> "状态未知(UNKNOWN)";
            default -> "未知(" + status + ")";
        };
    }

    private String formatJobStatus(Integer status) {
        if (status == null) return "未知";
        return switch (status) {
            case 0 -> "待执行";
            case 1 -> "执行中";
            case 2 -> "成功";
            case 3 -> "失败";
            case 4 -> "超时";
            case 5 -> "已取消";
            case 6 -> "状态未知(UNKNOWN)";
            default -> "未知(" + status + ")";
        };
    }

    private int getConfigMaxOutputLines() {
        try {
            SystemConfig config = systemConfigRepository.findByConfigKey("ai.tool.output-max-lines").orElse(null);
            if (config != null && config.getConfigValue() != null && !config.getConfigValue().isBlank()) {
                int parsed = Integer.parseInt(config.getConfigValue().trim());
                if (parsed > 0) return parsed;
            }
        } catch (Exception ignored) {}
        return DEFAULT_MAX_OUTPUT_LINES;
    }

    private String tailOutput(String text, int maxLines, int maxChars) {
        String tailed = tailLines(text, maxLines);
        if (tailed.length() <= maxChars) {
            return tailed;
        }
        int omitted = tailed.length() - maxChars;
        return "...(省略前 " + omitted + " 字符)\n" + tailed.substring(omitted);
    }

    private String tailLines(String text, int maxLines) {
        String[] lines = text.split("\n");
        if (lines.length <= maxLines) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("...(省略前 ").append(lines.length - maxLines).append(" 行)\n");
        for (int i = lines.length - maxLines; i < lines.length; i++) {
            sb.append(lines[i]);
            if (i < lines.length - 1) {
                sb.append("\n");
            }
        }
        return sb.toString();
    }
}
