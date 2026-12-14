package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.AuditLogService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiSchedulerService {

    private final AiScheduledTaskRepository scheduledTaskRepository;
    private final AiInspectReportRepository reportRepository;
    private final AuditLogService auditLogService;
    private final TaskScheduler taskScheduler;
    private final SensitiveDataFilter sensitiveDataFilter;
    private final ScheduledTaskNotifier scheduledTaskNotifier;
    private final InspectExecutionService inspectExecutionService;
    private final ScheduledTargetResolver targetResolver;
    private final AiSecurityScanScheduleService securitySchedules;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AiScheduleOccurrenceService occurrences;

    private final Map<Long, ScheduledFuture<?>> scheduledFutures = new ConcurrentHashMap<>();

    public void init() {
        List<AiScheduledTask> enabledTasks = scheduledTaskRepository.findByEnabledTrueOrderByCreatedAtDesc();
        for (AiScheduledTask task : enabledTasks) {
            scheduleTask(task);
        }
        log.info("Loaded {} enabled scheduled tasks", enabledTasks.size());
    }

    @PreDestroy
    public void destroy() {
        scheduledFutures.values().forEach(f -> f.cancel(false));
        scheduledFutures.clear();
    }

    public void scheduleTask(AiScheduledTask task) {
        cancelTask(task.getId());
        if (task.requiresCreatorReview()) {
            log.info("Scheduled task {} needs review by its creator before it can run", task.getId());
            return;
        }
        try {
            String cronExpr = normalizeCronExpression(task.getCronExpression());
            java.time.ZoneId zone;
            try { zone = java.time.ZoneId.of(task.getTimeZone() == null || task.getTimeZone().isBlank()
                    ? "Asia/Shanghai" : task.getTimeZone()); }
            catch (RuntimeException invalid) { zone = java.time.ZoneId.of("Asia/Shanghai"); }
            CronTrigger trigger = new CronTrigger(cronExpr, zone);
            ScheduledFuture<?> future = taskScheduler.schedule(
                    () -> executeScheduledTask(task.getId()),
                    trigger
            );
            scheduledFutures.put(task.getId(), future);
            log.info("Scheduled task [{}] id={} cron={}", task.getName(), task.getId(), task.getCronExpression());
        } catch (Exception e) {
            log.error("Failed to schedule task [{}]: {}", task.getName(), e.getMessage());
        }
    }

    /** Validates the six-field Spring cron syntax before a schedule is persisted or enabled. */
    public static String normalizeCronExpression(String value) {
        if (value == null || value.isBlank()) {
            throw new com.easyshell.server.common.exception.BusinessException(400, "CRON_EXPRESSION_INVALID");
        }
        String normalized = value.trim().replace('?', '*');
        try {
            CronExpression.parse(normalized);
            return normalized;
        } catch (IllegalArgumentException invalid) {
            throw new com.easyshell.server.common.exception.BusinessException(400, "CRON_EXPRESSION_INVALID");
        }
    }

    public void cancelTask(Long taskId) {
        ScheduledFuture<?> future = scheduledFutures.remove(taskId);
        if (future != null) {
            future.cancel(false);
            log.info("Cancelled scheduled task id={}", taskId);
        }
    }

    public void executeScheduledTaskAsync(Long scheduledTaskId, Long actorId) {
        users.requireActive(actorId);
        AiScheduledTask task = scheduledTaskRepository.findById(scheduledTaskId)
                .orElseThrow(() -> new com.easyshell.server.common.exception.BusinessException(404, "NOT_FOUND"));
        requireCreator(task, actorId);
        requireCreatorReviewComplete(task);
        taskScheduler.schedule(() -> executeScheduledTask(scheduledTaskId, true, actorId),
                java.time.Instant.now());
    }

    public static void requireCreator(AiScheduledTask task, Long actorId) {
        if (actorId == null || !actorId.equals(task.getCreatedBy())) {
            throw new com.easyshell.server.common.exception.BusinessException(403, "SCHEDULE_CREATOR_ONLY");
        }
    }

    public static void requireCreatorReviewComplete(AiScheduledTask task) {
        if (task.requiresCreatorReview()) {
            throw new com.easyshell.server.common.exception.BusinessException(409, "SCHEDULE_CREATOR_REVIEW_REQUIRED");
        }
    }

    public void executeScheduledTask(Long scheduledTaskId) {
        executeScheduledTask(scheduledTaskId, false, null);
    }

    private void executeScheduledTask(Long scheduledTaskId, boolean manualRun, Long triggerActor) {
        AiScheduledTask scheduledTask = scheduledTaskRepository.findById(scheduledTaskId).orElse(null);
        if (scheduledTask == null) {
            log.warn("Scheduled task {} not found, skipping", scheduledTaskId);
            return;
        }
        if (scheduledTask.requiresCreatorReview() || (manualRun && !triggerActor.equals(scheduledTask.getCreatedBy()))) {
            log.warn("Scheduled task {} failed its creator check, skipping", scheduledTaskId);
            return;
        }
        if (!manualRun && !scheduledTask.getEnabled()) {
            log.warn("Scheduled task {} disabled, skipping", scheduledTaskId);
            return;
        }
        if (scheduledTask.isSecurityScan()) {
            securitySchedules.execute(scheduledTask, manualRun, triggerActor);
            return;
        }
        String occurrenceId = null;
        if (occurrences != null) {
            occurrenceId = occurrences.claim(scheduledTaskId, scheduledTask.getTimeZone(), manualRun);
            if (occurrenceId == null) {
                log.info("Scheduled task {} slot already claimed by another instance", scheduledTaskId);
                return;
            }
        }
        if (scheduledTask.executionActor() == null || scheduledTask.executionActor() <= 0) {
            log.warn("Scheduled task {} has no valid owner, skipping", scheduledTaskId);
            if (occurrenceId != null) occurrences.failed(occurrenceId, "Execution account is not bound");
            saveReport(scheduledTask,"执行账号未绑定",null,"failed");
            auditFailure(scheduledTask,triggerActor,manualRun,"Execution account is not bound");
            return;
        }

        log.info("Executing scheduled task [{}] id={}", scheduledTask.getName(), scheduledTask.getId());

        AiInspectReport runningReport = null;
        try {
        List<String> agentIds = targetResolver.resolve(scheduledTask);
        if (agentIds.isEmpty()) {
            log.warn("No agents resolved for scheduled task [{}]", scheduledTask.getName());
            if (occurrenceId != null) occurrences.failed(occurrenceId, "No target hosts");
            saveReport(scheduledTask, "无可用目标主机", null, "failed");
            auditFailure(scheduledTask,triggerActor,manualRun,"No target hosts");
            return;
        }

        String script = resolveScript(scheduledTask);
        if (script == null || script.isBlank()) {
            log.warn("No script resolved for scheduled task [{}]", scheduledTask.getName());
            if (occurrenceId != null) occurrences.failed(occurrenceId, "Empty script");
            saveReport(scheduledTask, "脚本内容为空", null, "failed");
            auditFailure(scheduledTask,triggerActor,manualRun,"Empty script");
            return;
        }

            users.requireActive(scheduledTask.executionActor());
            if (manualRun) users.requireActive(triggerActor);
            TaskCreateRequest request = new TaskCreateRequest();
            request.setName("[定时] " + scheduledTask.getName());
            request.setScriptContent(script);
            request.setAgentIds(agentIds);
            request.setTimeoutSeconds(120);
            // The task ID is not yet bound to the final script and targets, so it cannot justify a risk-gate exemption.
            // Until that exact binding exists, the single dispatch gate rejects scheduled inspections with any risk other than LOW.
            var execution = inspectExecutionService.create(scheduledTask, request);
            runningReport = execution.report();
            Task task = execution.task();
            if ("pending_confirmation".equals(runningReport.getStatus())) {
                if (occurrenceId != null) occurrences.sent(occurrenceId, runningReport.getId(), task.getId());
                Long actor=manualRun ? triggerActor : scheduledTask.executionActor();
                auditLogService.log(actor,actorName(actor),"SCHEDULED_TASK_CONFIRMATION_REQUIRED","ai_scheduled_task",
                        String.valueOf(scheduledTaskId),"executionAccount="+scheduledTask.executionActor()+", task="+task.getId()
                                +", source="+(manualRun ? "manual" : "scheduler"),null,"pending");
                scheduledTask.setLastRunAt(LocalDateTime.now());scheduledTaskRepository.save(scheduledTask);
                return;
            }

            // Both LOW and confirmed runs are observed by the same durable tracker and
            // postprocessor. Never run a second analysis/notification path here.
            String status="running";
            if (occurrenceId != null) occurrences.sent(occurrenceId, runningReport.getId(), task.getId());

            scheduledTask.setLastRunAt(LocalDateTime.now());
            scheduledTaskRepository.save(scheduledTask);

            Long auditActor = manualRun ? triggerActor : scheduledTask.executionActor();
            auditLogService.log(auditActor, users.requireActive(auditActor).getUsername(),
                    "SCHEDULED_TASK_EXECUTE", "ai_scheduled_task",
                    String.valueOf(scheduledTask.getId()),
                    "executionAccount=" + scheduledTask.executionActor() + ", source=" + (manualRun ? "manual" : "scheduler") + ", status=" + status,
                    manualRun ? null : "scheduler", status);

        } catch (Exception e) {
            Long auditActor = manualRun ? triggerActor : scheduledTask.executionActor();
            auditLogService.log(auditActor, actorName(auditActor), runningReport==null ? "SCHEDULED_TASK_EXECUTE" : "SCHEDULED_TASK_BOOKKEEPING", "ai_scheduled_task",
                    String.valueOf(scheduledTaskId), "executionAccount=" + scheduledTask.executionActor()
                            + ", source=" + (manualRun ? "manual" : "scheduler")
                            + (runningReport==null ? ", submission failed" : ", bookkeeping failed after submission"),
                    manualRun ? null : "scheduler", "failure");
            log.error("Failed to execute scheduled task id={} ({})", scheduledTaskId, e.getClass().getSimpleName());
            // Update the EXISTING running report instead of creating a duplicate
            if (runningReport != null) {
                preserveCommittedExecution(runningReport);
                reportRepository.save(runningReport);
                if (occurrenceId != null) occurrences.unknown(occurrenceId, runningReport.getId(),
                        runningReport.getExecutionTaskId(), "Bookkeeping failed after submission");
            } else {
                if (occurrenceId != null) occurrences.failed(occurrenceId, e.getMessage());
                saveReport(scheduledTask, sensitiveDataFilter.filter("执行异常: " + e.getMessage()), null,
                        e instanceof com.easyshell.server.common.exception.BusinessException business
                                && business.getCode()==449 ? "blocked" : "failed");
            }
            scheduledTask.setLastRunAt(LocalDateTime.now());
            scheduledTaskRepository.save(scheduledTask);
        }
    }

    static void preserveCommittedExecution(AiInspectReport report) {
        // Submission is already durable; bookkeeping failures cannot describe its outcome.
        if(report.getExecutionTaskId()!=null) report.setStatus("running");
        else if(report.getPendingTaskId()!=null) report.setStatus("pending_confirmation");
        report.setAiAnalysis("Bookkeeping failed after submission; execution status will be reconciled from durable task records.");
    }

    private String actorName(Long actor) {
        try { return users.requireActive(actor).getUsername(); }
        catch (RuntimeException unavailable) { return "account:" + actor; }
    }

    private void auditFailure(AiScheduledTask scheduled,Long triggerActor,boolean manualRun,String reason) {
        Long actor=manualRun ? triggerActor : scheduled.executionActor();
        auditLogService.log(actor,actorName(actor),"SCHEDULED_TASK_EXECUTE","ai_scheduled_task",
                String.valueOf(scheduled.getId()),"executionAccount="+scheduled.executionActor()+", source="
                        +(manualRun ? "manual" : "scheduler")+", "+reason,manualRun ? null : "scheduler","failure");
    }

    private String resolveScript(AiScheduledTask task) {
        if (task.getScriptTemplate() != null && !task.getScriptTemplate().isBlank()) {
            return task.getScriptTemplate();
        }

        return getBuiltInTemplate(task.getTaskType());
    }

    private AiInspectReport saveReport(AiScheduledTask task, String scriptOutput, String aiAnalysis, String status) {
        AiInspectReport report = new AiInspectReport();
        report.setScheduledTaskId(task.getId());
        report.setTaskType(task.getTaskType());
        report.setTaskName(task.getName());
        report.setTargetSummary(task.getTargetType() + ": " + task.getTargetIds());
        report.setScriptOutput(scriptOutput);
        report.setAiAnalysis(aiAnalysis);
        report.setStatus(status);
        report.setCreatedBy(task.executionActor());
        return reportRepository.save(report);
    }

    public record BuiltInTemplate(String type, String name, String description, String script, String aiPrompt) {}

    private static final String SYSTEM_HEALTH_SCRIPT = """
            #!/bin/bash
            echo "=== 系统基本信息 ==="
            uname -a
            uptime
            echo ""
            echo "=== CPU 使用率 ==="
            top -bn1 | head -5
            echo ""
            echo "=== 内存使用 ==="
            free -h
            echo ""
            echo "=== 磁盘使用 ==="
            df -h
            echo ""
            echo "=== 系统负载 ==="
            cat /proc/loadavg
            echo ""
            echo "=== 僵尸进程 ==="
            ps aux | awk '$8=="Z"' | head -10
            echo "僵尸进程数: $(ps aux | awk '$8=="Z"' | wc -l)"
            echo ""
            echo "=== 最近登录 ==="
            last -10 2>/dev/null || echo "无法获取"
            echo ""
            echo "=== 系统日志错误(最近) ==="
            journalctl -p err --since "1 hour ago" --no-pager 2>/dev/null | tail -20 || dmesg | tail -20
            """;

    private static final String SOFTWARE_DETECT_SCRIPT = """
            #!/bin/bash
            echo "===DETECTION_START==="
            echo "--- SOFTWARE ---"
            for svc in nginx apache2 httpd mysql mysqld mariadb postgres postgresql java php-fpm node python3 redis-server mongod docker; do
                pid=$(pgrep -x "$svc" 2>/dev/null | head -1)
                if [ -z "$pid" ]; then
                    pid=$(pgrep -f "^/.*/$svc" 2>/dev/null | head -1)
                fi
                if [ -n "$pid" ]; then
                    ver=""
                    ports=""
                    stype="service"
                    case "$svc" in
                        nginx) ver=$(nginx -v 2>&1 | sed 's/.*\\///' | head -1); stype="service" ;;
                        mysql|mysqld|mariadb) ver=$(mysql --version 2>/dev/null | grep -oP '\\d+\\.\\d+\\.\\d+' | head -1); stype="database" ;;
                        postgres|postgresql) ver=$(postgres --version 2>/dev/null | grep -oP '\\d+\\.\\d+' | head -1); stype="database" ;;
                        java) ver=$(java -version 2>&1 | head -1 | grep -oP '"[^"]+"' | tr -d '"'); stype="runtime" ;;
                        node) ver=$(node --version 2>/dev/null | tr -d 'v'); stype="runtime" ;;
                        python3) ver=$(python3 --version 2>&1 | grep -oP '\\d+\\.\\d+\\.\\d+'); stype="runtime" ;;
                        redis-server) ver=$(redis-server --version 2>/dev/null | grep -oP 'v=\\K[\\d.]+'); stype="database" ;;
                        docker) ver=$(docker --version 2>/dev/null | grep -oP '\\d+\\.\\d+\\.\\d+'); stype="container_engine" ;;
                    esac
                    ports=$(ss -tlnp 2>/dev/null | grep "pid=$pid" | awk '{print $4}' | grep -oP '\\d+$' | sort -u | tr '\\n' ',' | sed 's/,$//')
                    echo "SW|$svc|$ver|$stype|$pid|$ports"
                fi
            done
            echo "--- DOCKER_CONTAINERS ---"
            if command -v docker &> /dev/null && docker info &>/dev/null; then
                docker ps -a --format '{{.Names}}|{{.Image}}|{{.Status}}|{{.Ports}}' 2>/dev/null
            else
                echo "NO_DOCKER"
            fi
            echo "===DETECTION_END==="
            """;

    private static final String SECURITY_AUDIT_SCRIPT = """
            #!/bin/bash
            echo "=== SSH 配置 ==="
            grep -E "^(PermitRootLogin|PasswordAuthentication|Port)" /etc/ssh/sshd_config 2>/dev/null || echo "无法读取 SSH 配置"
            echo ""
            echo "=== 防火墙状态 ==="
            if command -v ufw &>/dev/null; then ufw status 2>/dev/null; elif command -v firewall-cmd &>/dev/null; then firewall-cmd --state 2>/dev/null && firewall-cmd --list-all 2>/dev/null; else iptables -L -n 2>/dev/null | head -30; fi
            echo ""
            echo "=== 可登录用户 ==="
            grep -v '/nologin\\|/false' /etc/passwd | cut -d: -f1,3,7
            echo ""
            echo "=== 无密码用户 ==="
            awk -F: '($2=="" || $2=="!") {print $1}' /etc/shadow 2>/dev/null || echo "无权限"
            echo ""
            echo "=== SUID 文件 ==="
            find / -perm -4000 -type f 2>/dev/null | head -20
            echo ""
            echo "=== 最近修改的系统文件 ==="
            find /etc -mtime -7 -type f 2>/dev/null | head -20
            echo ""
            echo "=== 异常监听端口 ==="
            ss -tlnp 2>/dev/null | grep -v "127.0.0.1\\|::1"
            """;

    private static final String DISK_CAPACITY_SCRIPT = """
            #!/bin/bash
            echo "=== 磁盘使用 ==="
            df -h
            echo ""
            echo "=== Inode 使用 ==="
            df -i
            echo ""
            echo "=== 大文件 TOP 20 ==="
            find / -xdev -type f -size +100M 2>/dev/null | head -20 | xargs ls -lh 2>/dev/null
            echo ""
            echo "=== 大目录 TOP 10 ==="
            du -sh /var/log/* 2>/dev/null | sort -rh | head -10
            echo ""
            echo "=== 可清理的日志文件 ==="
            find /var/log -name "*.gz" -o -name "*.old" -o -name "*.1" 2>/dev/null | head -20
            """;

    private static final String DOCKER_HEALTH_SCRIPT = """
            #!/bin/bash
            echo "=== Docker 引擎状态 ==="
            docker info 2>/dev/null | head -20 || echo "Docker 未安装或未运行"
            echo ""
            echo "=== 运行中的容器 ==="
            docker ps --format 'table {{.Names}}\\t{{.Status}}\\t{{.Ports}}' 2>/dev/null
            echo ""
            echo "=== 停止的容器 ==="
            docker ps -f status=exited --format 'table {{.Names}}\\t{{.Status}}' 2>/dev/null
            echo ""
            echo "=== 容器资源使用 ==="
            docker stats --no-stream --format 'table {{.Name}}\\t{{.CPUPerc}}\\t{{.MemUsage}}\\t{{.NetIO}}' 2>/dev/null
            echo ""
            echo "=== 悬空镜像 ==="
            docker images -f dangling=true 2>/dev/null
            echo ""
            echo "=== 磁盘使用 ==="
            docker system df 2>/dev/null
            """;

    public static final Map<String, BuiltInTemplate> BUILT_IN_TEMPLATES = Map.copyOf(Map.of(
            "inspect", new BuiltInTemplate(
                    "inspect", "System Inspection",
                    "Check CPU, memory, disks, load, and zombie processes.",
                    SYSTEM_HEALTH_SCRIPT,
                    "Analyze the system inspection results. Identify anomalies and suggest improvements."),
            "detect", new BuiltInTemplate(
                    "detect", "Software Detection",
                    "Identify software and Docker containers running on the host.",
                    SOFTWARE_DETECT_SCRIPT,
                    "Summarize the detected software. Flag outdated versions and components that may pose security risks."),
            "security", new BuiltInTemplate(
                    "security", "Security Audit",
                    "Review SSH and firewall configuration, user accounts, and SUID files.",
                    SECURITY_AUDIT_SCRIPT,
                    "Summarize the audit findings by severity and suggest remediation."),
            "disk", new BuiltInTemplate(
                    "disk", "Disk Check",
                    "Check disk and inode usage and locate large files and directories.",
                    DISK_CAPACITY_SCRIPT,
                    "Identify partitions running low on space and suggest cleanup options."),
            "docker_health", new BuiltInTemplate(
                    "docker_health", "Docker Health Check",
                    "Check Docker Engine, container health, images, networks, and volumes.",
                    DOCKER_HEALTH_SCRIPT,
                    "Identify unhealthy containers and resources that may need cleanup.")));

    public static String getBuiltInTemplate(String taskType) {
        BuiltInTemplate template = BUILT_IN_TEMPLATES.get(taskType);
        return template == null ? null : template.script();
    }
}
