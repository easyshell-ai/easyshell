package com.easyshell.server.ai.service;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

@Slf4j
@Service
public class ScheduledTaskNotifier {
    private final ChannelMessageRouter channelMessageRouter;
    private final ScheduledModelCalls models;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.ai.security.SensitiveDataFilter sensitiveDataFilter;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.service.AuditLogService audit;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.repository.UserRepository users;

    public ScheduledTaskNotifier(@Lazy ChannelMessageRouter channelMessageRouter,
                                 ScheduledModelCalls models) {
        this.channelMessageRouter = channelMessageRouter;
        this.models = models;
    }

    private static final int MAX_ANALYSIS_LENGTH = 1500;

    /**
     * Decide whether to send a push notification under the configured policy.
     *
     * @param task the scheduled task
     * @param report the inspection report
     * @param notifyStrategy none, always, on_alert, on_failure, or ai_decide
     * @param notifyChannels the notification channels
     */
    public void notify(AiScheduledTask task, AiInspectReport report,
                        String notifyStrategy, List<String> notifyChannels) {
        notifyWithOutcome(task,report,notifyStrategy,notifyChannels);
    }

    public String notifyWithOutcome(AiScheduledTask task,AiInspectReport report,String notifyStrategy,List<String> notifyChannels) {
        if (notifyStrategy == null || "none".equals(notifyStrategy) || notifyChannels == null || notifyChannels.isEmpty()) {
            return "skipped";
        }

        String status = report.getStatus();
        String aiAnalysis = report.getAiAnalysis();

        boolean shouldNotify = switch (notifyStrategy) {
            case "always" -> true;
            case "on_alert" -> isAlertDetected(aiAnalysis);
            case "on_failure" -> "failed".equals(status);
            case "ai_decide" -> askAiIfShouldNotify(task, aiAnalysis);
            default -> false;
        };

        if (!shouldNotify) {
            log.debug("Notification skipped for task [{}], strategy={}, status={}", task.getName(), notifyStrategy, status);
            return "skipped";
        }

        String message = sensitiveDataFilter.filter(formatNotification(task, report));
        List<String> channels = notifyChannels.stream().map(ChannelMessageRouter::normalizeChannelKey).distinct().toList();
        boolean anyAccepted = false;
        boolean allAccepted = true;
        boolean anyUnknown = false;
        boolean anyRejected = false;
        for (String channel : channels) {
            ChannelMessageRouter.PushReceipt receipt;
            try {
                receipt = channelMessageRouter.pushMessageDetailed(channel, message);
            } catch (RuntimeException failure) {
                receipt = new ChannelMessageRouter.PushReceipt(PushOutcome.UNKNOWN, Map.of());
            }
            PushOutcome outcome = receipt.outcome();
            anyAccepted |= outcome == PushOutcome.DELIVERED;
            allAccepted &= outcome == PushOutcome.DELIVERED && !receipt.partial();
            anyUnknown |= outcome == PushOutcome.UNKNOWN;
            anyRejected |= outcome == PushOutcome.PUSH_FAILED;
            auditReceipt(report, channel, receipt);
        }
        if (allAccepted) return "delivered";
        if (anyAccepted) return "partial";
        if (anyUnknown) return "unknown";
        return anyRejected ? "failed" : "skipped";
    }

    private void auditReceipt(AiInspectReport report, String channel, ChannelMessageRouter.PushReceipt receipt) {
        Long actorId = report.getCreatedBy();
        String username = "account:" + actorId;
        try {
            if (actorId != null) username = users.findById(actorId).map(user -> user.getUsername()).orElse(username);
        } catch (RuntimeException unavailable) {
            log.warn("Notification audit actor unavailable for report {}", report.getId());
        }
        PushOutcome outcome = receipt.outcome();
        String result = switch (outcome) {
            case DELIVERED -> receipt.partial() ? "partial" : "delivered";
            case UNKNOWN -> "unknown";
            case PUSH_FAILED -> "failed";
            default -> "skipped";
        };
        try {
            String channelLabel = outcome == PushOutcome.CHANNEL_UNKNOWN ? "unknown" : channel;
            audit.log(actorId, username, "SCHEDULED_REPORT_NOTIFY", "ai_inspect_report",
                    String.valueOf(report.getId()), "channel=" + channelLabel + ", outcome=" + outcome.code()
                            + ", targets=" + receipt.targets(), null, result);
        } catch (RuntimeException unavailable) {
            log.warn("Notification audit write failed for report {}", report.getId());
        }
    }

    /**
     * Format the notification message.
     */
    private String formatNotification(AiScheduledTask task, AiInspectReport report) {
        String status = report.getStatus();
        String emoji = switch (status) {
            case "success" -> "✅";
            case "failed" -> "❌";
            default -> "ℹ️";
        };

        boolean hasAlert = isAlertDetected(report.getAiAnalysis());
        if (hasAlert && "success".equals(status)) {
            emoji = "⚠️";
        }

        StringBuilder sb = new StringBuilder();
        sb.append(emoji).append(" Scheduled Task / 定时任务通知\n");
        sb.append("━━━━━━━━━━━━━━━━━━\n");
        sb.append("📋 Task / 任务: ").append(task.getName()).append("\n");
        sb.append("🕐 Time / 时间: ").append(Instant.now()).append("\n");
        sb.append("📊 Status / 状态: ").append(translateStatus(status));
        if (hasAlert) {
            sb.append(" (Alert Detected / 发现告警)");
        }
        sb.append("\n");

        if (report.getAiAnalysis() != null && !report.getAiAnalysis().isBlank()) {
            sb.append("\n📝 AI Analysis / AI 分析摘要:\n");
            appendSummary(sb, report.getAiAnalysis());
        } else {
            if (task.getAiPrompt() != null && !task.getAiPrompt().isBlank()) {
                sb.append("\nAI analysis unavailable / AI 分析不可用\n");
            }
            if (report.getScriptOutput() != null && !report.getScriptOutput().isBlank()) {
                sb.append("\n📄 Output / 执行输出摘要:\n");
                appendSummary(sb, report.getScriptOutput());
            }
        }

        sb.append("\n\n💬 Reply to inquire AI about this report / 回复此消息可继续向 AI 询问本次报告详情");
        return sb.toString();
    }

    private void appendSummary(StringBuilder message, String text) {
        // Truncating first can split a value that the filter needs to see in full.
        String masked = sensitiveDataFilter.filter(text);
        message.append(masked, 0, Math.min(masked.length(), MAX_ANALYSIS_LENGTH));
        if (masked.length() > MAX_ANALYSIS_LENGTH) message.append("\n...(Truncated / 已截断)");
    }

    /**
     * Check the AI analysis result for alert keywords.
     */
    private boolean isAlertDetected(String aiAnalysis) {
        if (aiAnalysis == null || aiAnalysis.isBlank()) return false;
        String lower = aiAnalysis.toLowerCase();
        return ALERT_KEYWORDS.stream().anyMatch(lower::contains);
    }

    /**
     * Ask the AI whether the current analysis result warrants a notification.
     */
    private boolean askAiIfShouldNotify(AiScheduledTask task, String aiAnalysis) {
        if (aiAnalysis == null || aiAnalysis.isBlank()) return false;
        String userNotifyPrompt = task.getNotifyAiPrompt();
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("You are a server monitoring assistant. Based on the following AI analysis report of a scheduled server inspection, ")
                    .append("decide whether this report contains anything important enough to warrant sending a notification to the operations team. ")
                    .append("Consider: critical errors, security risks, resource exhaustion, service failures, or any anomalies that need human attention. ")
                    .append("Normal healthy status reports do NOT need notification.\n");
            if (userNotifyPrompt != null && !userNotifyPrompt.isBlank()) {
                sb.append("\nAdditional user-defined notification criteria:\n")
                        .append(sensitiveDataFilter.filter(userNotifyPrompt)).append("\n");
            }
            sb.append("\nReply with ONLY 'YES' or 'NO'.\n\n")
                    .append("Analysis Report:\n").append(sensitiveDataFilter.filter(aiAnalysis.length() > 2000 ? aiAnalysis.substring(0, 2000) : aiAnalysis));
            String result = models.call(task, sb.toString(), 60);
            return result != null && result.trim().regionMatches(true, 0, "YES", 0, 3);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Notification decision interrupted");
        } catch (Exception e) {
            log.warn("AI notification decision failed, defaulting to notify: {}", e.getClass().getSimpleName());
            return true;
        }
    }

    private String translateStatus(String status) {
        return switch (status) {
            case "success" -> "Success / 成功";
            case "failed" -> "Failed / 失败";
            case "running" -> "Running / 执行中";
            default -> status;
        };
    }

    private static final Set<String> ALERT_KEYWORDS = Set.of(
            "严重", "危险", "紧急", "critical",
            "异常", "告警", "磁盘空间不足", "内存不足",
            "cpu 使用率过高", "安全风险",
            "error", "warning", "alert", "fatal",
            "failure", "failed", "timeout", "unreachable",
            "out of memory", "oom", "disk full", "no space left",
            "high risk", "vulnerability", "unauthorized",
            "connection refused", "service down", "not responding"
    );
}
