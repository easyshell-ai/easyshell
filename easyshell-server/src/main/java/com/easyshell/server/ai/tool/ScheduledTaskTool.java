package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.service.AiSchedulerService;
import com.easyshell.server.ai.service.InspectReportAccessService;
import com.easyshell.server.ai.service.ScheduledScriptCron;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.repository.UserRepository;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import org.springframework.data.domain.Page;

@Component
public class ScheduledTaskTool {

    private final AiScheduledTaskRepository scheduledTaskRepository;
    private final AiInspectReportRepository reportRepository;
    private final AiSchedulerService schedulerService;
    private final InspectReportAccessService reportAccess;

    private final UserRepository users;
    private Long currentUserId;

    public ScheduledTaskTool(AiScheduledTaskRepository scheduledTaskRepository,
                             AiInspectReportRepository reportRepository, AiSchedulerService schedulerService,
                             UserRepository users, InspectReportAccessService reportAccess) {
        this.scheduledTaskRepository = scheduledTaskRepository;
        this.reportRepository = reportRepository;
        this.schedulerService = schedulerService;
        this.users = users;
        this.reportAccess = reportAccess;
    }

    public ScheduledTaskTool forUser(Long userId, String sourceIp) {
        ScheduledTaskTool bound = new ScheduledTaskTool(scheduledTaskRepository, reportRepository, schedulerService, users, reportAccess);
        bound.currentUserId = userId;
        return bound;
    }

    private boolean hasIdentity() { return currentUserId != null && currentUserId > 0
            && users.findById(currentUserId).filter(u -> Integer.valueOf(1).equals(u.getStatus())).isPresent(); }

    @Tool(description = "查询所有定时巡检任务列表，包括名称、Cron 表达式、启用状态、上次执行时间等")
    public String listScheduledTasks() {
        if (!hasIdentity()) return "错误：无法确定当前用户身份，已拒绝查询。";
        List<AiScheduledTask> tasks = scheduledTaskRepository.findAllByOrderByCreatedAtDesc();
        if (tasks.isEmpty()) {
            return "当前没有配置任何定时巡检任务";
        }

        StringBuilder sb = new StringBuilder("定时巡检任务列表:\n");
        for (AiScheduledTask t : tasks) {
            sb.append(String.format("- [ID:%d] %s | 类型: %s | Cron: %s | 时区: %s | 回拨: %s | 状态: %s | 上次执行: %s\n",
                    t.getId(),
                    t.getName(),
                    t.getTaskType(),
                    t.getCronExpression(),
                    ScheduledScriptCron.storedZone(t),
                    t.getOverlapPolicy(),
                    t.getEnabled() ? "启用" : "禁用",
                    t.getLastRunAt() != null ? StorageTime.iso(t.getLastRunAt()) : "从未执行"));
        }
        return sb.toString();
    }

    @Tool(description = "查询最近的巡检报告列表，包括任务名称、状态、AI 分析摘要等")
    public String getInspectReports(@ToolParam(description = "返回条数，默认 10") int limit) {
        if (!hasIdentity()) return "错误：无法确定当前用户身份，已拒绝查询。";
        if (limit <= 0) limit = 10;
        if (limit > 50) limit = 50;

        Page<AiInspectReport> page;
        try {
            page = reportAccess.page(currentUserId, 0, limit);
        } catch (Exception e) {
            return "错误：巡检报告不可用，无法验证完整来源或主机权限。";
        }
        if (page.isEmpty()) return "暂无可查看的巡检报告。部分历史报告可能不可用。";
        List<AiInspectReport> reports = page.getContent();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("巡检报告 (共 %d 条，显示 %d 条；部分历史报告可能不可用):\n\n", page.getTotalElements(), reports.size()));

        for (AiInspectReport r : reports) {
            sb.append(String.format("[ID:%d] %s | 类型: %s | 状态: %s | 时间: %s\n",
                    r.getId(),
                    r.getTaskName(),
                    r.getTaskType(),
                    r.getStatus(),
                    StorageTime.iso(r.getCreatedAt())));
            if (r.getAiAnalysis() != null && !r.getAiAnalysis().isBlank()) {
                String analysis = r.getAiAnalysis().length() > 200
                        ? r.getAiAnalysis().substring(0, 200) + "..."
                        : r.getAiAnalysis();
                sb.append("  AI 分析摘要: ").append(analysis).append("\n");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    @Tool(description = "手动触发指定的定时巡检任务立即执行")
    public String triggerScheduledTask(@ToolParam(description = "定时任务 ID") Long id) {
        if (!hasIdentity()) return "错误：无法确定当前用户身份，已拒绝操作。";
        try {
            AiScheduledTask task = scheduledTaskRepository.findById(id).orElse(null);
            if (task == null) {
                return "未找到 ID 为 " + id + " 的定时任务";
            }
            AiSchedulerService.requireCreator(task, currentUserId);
            var invocation = ServerToolInvocation.current();
            schedulerService.executeScheduledTaskAsync(task, currentUserId,
                    invocation == null ? null : "tool:" + invocation.id());
            return String.format("已提交定时任务 [%s] (ID:%d) 的运行请求，请在运行记录中查看审批与执行结果。", task.getName(), id);
        } catch (Exception e) {
            return "触发定时任务失败: " + e.getMessage();
        }
    }
}
