package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiScheduledTaskRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.ScheduleCalendar;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.TriggerContext;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiSchedulerService {

    private final AiScheduledTaskRepository scheduledTaskRepository;
    private final AuditLogService auditLogService;
    private final TaskScheduler taskScheduler;
    private final InspectExecutionService inspectExecutionService;
    private final AiSecurityScanScheduleService securitySchedules;
    private final LiteUserAccess users;
    private final AiScheduleOccurrenceService occurrences;
    private final ScheduledScriptClaims claims;

    private final Map<Long, ScheduledFuture<?>> scheduledFutures = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> {
                Thread thread = new Thread(task, "scheduled-script");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private long seedAfter;
    private long retrySeedAfter = -1;

    public void init() {
        scheduledTaskRepository.findByEnabledTrueAndTaskTypeIgnoreCase(AiScheduledTask.SECURITY_SCAN)
                .forEach(this::scheduleTask);
    }

    @PreDestroy
    public void destroy() {
        scheduledFutures.values().forEach(f -> f.cancel(false));
        scheduledFutures.clear();
        workers.shutdownNow();
    }

    public void scheduleTask(AiScheduledTask task) {
        if (!task.isSecurityScan() || !Boolean.TRUE.equals(task.getEnabled()) || task.requiresCreatorReview()) {
            cancelTask(task.getId());
            return;
        }
        Integer version = task.getDefinitionVersion();
        if (version == null) return;
        try {
            var trigger = new SecurityTrigger(ScheduledScriptCron.calendar(task));
            // Commit order and afterCommit delivery order can differ. Check the durable version
            // inside the same per-key operation that replaces the timer.
            scheduledFutures.compute(task.getId(), (id, previous) -> {
                if (!version.equals(scheduledTaskRepository.activeSecurityVersion(id))) return previous;
                var next = taskScheduler.schedule(() -> executeSecurity(id, version, null, trigger.planned), trigger);
                if (next == null) return previous;
                if (previous != null) previous.cancel(false);
                return next;
            });
        } catch (Exception e) {
            log.error("Failed to schedule task [{}]: {}", task.getName(), e.getMessage());
        }
    }

    /** Spring reschedules after completion. Carry the actual trigger instant across callback delays. */
    static final class SecurityTrigger implements Trigger {
        private final ScheduleCalendar calendar;
        private volatile Instant planned;

        SecurityTrigger(ScheduleCalendar calendar) { this.calendar = calendar; }

        @Override
        public Instant nextExecution(TriggerContext context) {
            Instant after = context.lastCompletion();
            if (after == null) after = context.getClock().instant();
            Instant previous = context.lastScheduledExecution();
            if (previous != null && previous.isAfter(after)) after = previous;
            planned = calendar.next(after);
            return planned;
        }
    }

    public static String normalizeCronExpression(String value) {
        return ScheduleCalendar.normalize(value);
    }

    public void cancelTask(Long taskId) {
        scheduledFutures.computeIfPresent(taskId, (id, future) -> {
            if (scheduledTaskRepository.activeSecurityVersion(id) != null) return future;
            future.cancel(false);
            log.info("Cancelled scheduled task id={}", taskId);
            return null;
        });
    }

    public void executeScheduledTaskAsync(Long scheduledTaskId, Long actorId) {
        AiScheduledTask task = scheduledTaskRepository.findById(scheduledTaskId)
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND"));
        executeScheduledTaskAsync(task, actorId, null);
    }

    public void executeScheduledTaskAsync(AiScheduledTask task, Long actorId, String requestKey) {
        users.requireActive(actorId);
        requireCreator(task, actorId);
        requireCreatorReviewComplete(task);
        long id = task.getId();
        Integer version = task.getDefinitionVersion();
        if (version == null || version < 1) throw new BusinessException(409, "SCHEDULE_DEFINITION_CHANGED");
        if (task.isSecurityScan()) {
            Instant requested = Instant.now().truncatedTo(ChronoUnit.MICROS);
            var manual = securitySchedules.prepareManual(id, version, actorId, requestKey);
            taskScheduler.schedule(() -> executeSecurity(id, version, manual, requested), requested);
        } else {
            handoff(claims.manual(id, version, actorId, requestKey));
        }
    }

    public static void requireCreator(AiScheduledTask task, Long actorId) {
        if (actorId == null || !actorId.equals(task.getCreatedBy())) {
            throw new BusinessException(403, "SCHEDULE_CREATOR_ONLY");
        }
    }

    public static void requireCreatorReviewComplete(AiScheduledTask task) {
        if (task.requiresCreatorReview()) {
            throw new BusinessException(409, "SCHEDULE_CREATOR_REVIEW_REQUIRED");
        }
    }

    private void executeSecurity(long id, Integer version, AiSecurityScanScheduleService.ManualRun manual, Instant planned) {
        if (planned == null) return;
        AiScheduledTask task = scheduledTaskRepository.findById(id).orElse(null);
        if (task == null || !task.isSecurityScan() || !Objects.equals(version, task.getDefinitionVersion())
                || task.requiresCreatorReview()) return;
        if (manual != null ? !manual.actor().equals(task.getCreatedBy()) : !Boolean.TRUE.equals(task.getEnabled())) return;
        var calendar = ScheduledScriptCron.calendar(task);
        if (manual == null && !calendar.next(planned.minusSeconds(1)).equals(planned)) return;
        securitySchedules.execute(task, planned, manual);
    }

    @Scheduled(fixedDelay = 1000)
    public void scanScripts() {
        claims.due().forEach(this::claim);
        if (seedAfter < 0) return;
        var page = claims.uninitialized(seedAfter);
        for (var candidate : page) {
            // Finish the pass before retrying. Keep only the earliest failed boundary, not
            // a queue of stale definitions. Successful seeds leave the query automatically.
            if (!claim(candidate) && retrySeedAfter < 0) retrySeedAfter = seedAfter;
            seedAfter = candidate.id();
        }
        if (page.size() < ScheduledScriptClaims.BATCH) {
            seedAfter = retrySeedAfter;
            retrySeedAfter = -1;
        }
    }

    private boolean claim(ScheduledScriptClaims.Candidate candidate) {
        try {
            handoff(claims.claim(candidate));
            return true;
        } catch (RuntimeException failure) {
            log.warn("Script claim failed schedule={} exception={}", candidate.id(), failure.getClass().getSimpleName());
            return false;
        }
    }

    private void handoff(String id) {
        if (id == null) return;
        try {
            workers.execute(() -> executeClaim(id));
        } catch (RejectedExecutionException rejected) {
            var pending = claims.pending(id);
            if (occurrences.failUnbound(id, "WORKER_QUEUE_FULL") && pending != null) {
                audit(pending, id, "SCHEDULED_TASK_EXECUTE", "WORKER_QUEUE_FULL", "failure");
            }
        }
    }

    private void executeClaim(String id) {
        ScheduledScriptClaims.Pending pending = null;
        InspectExecutionService.Execution execution;
        try {
            pending = claims.pending(id);
            if (pending == null) return;
            users.requireActive(pending.intent().actor());
            execution = inspectExecutionService.create(id);
        } catch (RuntimeException failure) {
            String reason = submissionFailure(failure);
            boolean failed = occurrences.failUnbound(id, reason);
            if (pending != null) {
                audit(pending, id, failed ? "SCHEDULED_TASK_EXECUTE" : "SCHEDULED_TASK_BOOKKEEPING",
                        failed ? reason : "check durable binding", "failure");
            }
            log.warn("Script submission failed occurrence={} reason={} exception={}",
                    id, reason, failure.getClass().getSimpleName());
            return;
        }

        // A committed task or confirmation is owned by the tracker, even when bookkeeping fails.
        boolean waiting = "pending_confirmation".equals(execution.report().getStatus());
        audit(pending, id, waiting ? "SCHEDULED_TASK_CONFIRMATION_REQUIRED" : "SCHEDULED_TASK_EXECUTE",
                "task=" + execution.task().getId(), waiting ? "pending" : "running");
    }

    private static String submissionFailure(RuntimeException failure) {
        if (!(failure instanceof BusinessException business)) return "SUBMISSION_FAILED";
        // Only public reason codes may reach history. Never copy scripts, provider messages or SQL errors.
        String code = Objects.toString(business.getErrorCode(), Objects.toString(business.getMessage(), ""));
        if (code.startsWith("DISPATCH_CONFIRMATION_UNAVAILABLE:")) return "DISPATCH_CONFIRMATION_UNAVAILABLE";
        return switch (code) {
            case "SCHEDULE_TARGET_BUSY", "SCHEDULE_CAPACITY_EXHAUSTED", "DISPATCH_CONFIRMATION_UNAVAILABLE" -> code;
            case "SCHEDULE_TARGETS_CHANGED" -> "TARGET_COVERAGE_INCOMPLETE";
            default -> "SUBMISSION_FAILED";
        };
    }

    private String actorName(Long actor) {
        try { return users.requireActive(actor).getUsername(); }
        catch (RuntimeException unavailable) { return "account:" + actor; }
    }

    private void audit(ScheduledScriptClaims.Pending pending, String id, String action, String detail, String status) {
        long actor = pending.intent().actor();
        boolean manual = pending.intent().manual();
        try {
            auditLogService.log(actor, actorName(actor), action, "ai_scheduled_task",
                    String.valueOf(pending.scheduleId()), "executionAccount=" + actor + ", source="
                            + (manual ? "manual" : "scheduler") + ", occurrence=" + id + ", " + detail,
                    manual ? null : "scheduler", status);
        } catch (RuntimeException failure) {
            log.warn("Script audit failed occurrence={} exception={}", id, failure.getClass().getSimpleName());
        }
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
