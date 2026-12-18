package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.service.InspectionJournal.Decision;
import com.easyshell.server.ai.service.InspectionJournal.Verdict;
import com.easyshell.server.service.AuditLogService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Claims precede external effects. Interrupted processing and uncertain notifications are never replayed. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduledReportPostprocessor {
    private static final String ANALYSIS_FAILED_NOTIFY_UNKNOWN = "analysis_failed_notify_unknown";
    private static final String READY = """
            postprocess_state='pending' AND status IN ('success','failed') AND execution_task_id IS NOT NULL
            AND output_coverage IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM ai_schedule_occurrence o WHERE o.report_id=ai_inspect_report.id
                            AND o.state NOT IN ('COMPLETED','FAILED'))
            AND NOT EXISTS (SELECT 1 FROM job j LEFT JOIN job_send_attempt a ON a.job_id=j.id
                            WHERE j.task_id=ai_inspect_report.execution_task_id
                              AND (j.status IN (0,1,6) OR a.state IN ('SEND_STARTED','UNKNOWN')))
            """;
    private final JdbcTemplate jdbc;
    private final AiInspectReportRepository reports;
    private final ScheduledModelCalls models;
    private final ScheduledTaskNotifier notifier;
    private final SensitiveDataFilter filter;
    private final AuditLogService audit;
    private final InspectionJournal journal;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 2, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                var thread = new Thread(task, "scheduled-postprocess");
                thread.setDaemon(true);
                return thread;
            });

    @Scheduled(fixedDelay = 5000)
    public void processPending() {
        try {
            workers.execute(this::drain);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            // The database is the backlog. Never claim, run inline, or enqueue more work at capacity.
        }
    }

    private void drain() {
        try {
            var expired = jdbc.queryForList("""
                    SELECT id FROM ai_inspect_report WHERE postprocess_state='processing_unknown'
                      AND analysis_deadline<=CURRENT_TIMESTAMP(6) ORDER BY analysis_deadline,id LIMIT 10
                    """, Long.class);
            for (Long id : expired) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    recover(id);
                } catch (RuntimeException failure) {
                    log.warn("SCHEDULE_RECOVERY_FAILED report={} error={}", id, failure.getClass().getSimpleName());
                }
            }
            var ids = jdbc.queryForList("SELECT id FROM ai_inspect_report WHERE " + READY
                    + " ORDER BY id LIMIT 10", Long.class);
            for (Long id : ids) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    process(id);
                } catch (RuntimeException failure) {
                    log.warn("SCHEDULE_POSTPROCESS_FAILED report={} error={}", id, failure.getClass().getSimpleName());
                }
            }
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_POSTPROCESS_SWEEP_FAILED error={}", failure.getClass().getSimpleName());
        }
    }

    void process(Long id) {
        if (jdbc.update("UPDATE ai_inspect_report SET postprocess_state='processing_unknown',"
                + "analysis_deadline=TIMESTAMPADD(SECOND,210,CURRENT_TIMESTAMP(6)) WHERE id=? AND "
                + READY, id) != 1) return;
        try {
            var report = reports.findById(id).orElseThrow();
            var schedule = journal.analysisTask(report, false);
            if (schedule == null) {
                journal.invalidate(id, false);
                return;
            }
            var result = new InspectionAnalysis(models, filter).analyze(schedule, report);
            if (Thread.interrupted()) throw new InterruptedException();
            complete(report, schedule, result, false);
        } catch (InterruptedException interrupted) {
            // The deadline sweep records the interruption without calling the model again.
            Thread.currentThread().interrupt();
        }
    }

    void recover(long id) {
        try {
            var report = reports.findById(id).orElseThrow();
            var schedule = journal.analysisTask(report, true);
            if (schedule == null) {
                journal.invalidate(id, true);
                return;
            }
            complete(report, schedule, new InspectionAnalysis.Result(null, "UNKNOWN", "MISSING", "UNKNOWN"), true);
        } catch (IllegalArgumentException invalid) {
            journal.invalidate(id, true);
        }
    }

    private void complete(AiInspectReport report, AiScheduledTask task, InspectionAnalysis.Result result, boolean expired) {
        var channels = task.getNotifyChannels() == null ? List.<String>of() : Arrays.stream(task.getNotifyChannels().split(","))
                .map(ChannelMessageRouter::normalizeChannelKey).filter(value -> !value.isEmpty()).distinct().toList();
        var decision = channels.isEmpty() ? Decision.SKIP : decide(task.getNotifyStrategy(), report.getStatus(), result);
        var verdict = new Verdict(result.severity(), result.coverage(), result.recommendation(), decision);
        boolean failed = task.getAiPrompt() != null && !task.getAiPrompt().isBlank() && result.summary() == null;
        report.setAiAnalysis(result.summary());
        String phase = switch (decision) {
            case UNKNOWN -> "decision_unknown";
            case SKIP -> outcomeState(failed, "skipped");
            case SEND -> outcomeState(failed, "unknown");
        };
        if (!journal.commit(report, verdict, channels, phase, expired)) return;
        auditAlert(report, verdict);
        if (decision != Decision.SEND) return;
        try {
            notifier.notifyWithOutcome(task, report, verdict, channels);
        } catch (RuntimeException uncertain) {
            log.warn("SCHEDULE_DELIVERY_UNCERTAIN report={} error={}", report.getId(), uncertain.getClass().getSimpleName());
        }
    }

    static Decision decide(String strategy, String status, InspectionAnalysis.Result result) {
        if (strategy == null) return Decision.SKIP;
        return switch (strategy) {
            case "always" -> Decision.SEND;
            case "on_failure" -> "failed".equals(status) ? Decision.SEND : Decision.SKIP;
            case "on_alert", "ai_decide" -> {
                if (!"COMPLETE".equals(result.coverage()) || "UNKNOWN".equals(result.severity())) yield Decision.UNKNOWN;
                if ("ai_decide".equals(strategy)) yield Decision.valueOf(result.recommendation());
                yield switch (result.severity()) {
                    case "WARNING", "CRITICAL" -> Decision.SEND;
                    case "NONE", "INFO" -> Decision.SKIP;
                    default -> Decision.UNKNOWN;
                };
            }
            default -> Decision.SKIP;
        };
    }

    static String outcomeState(boolean analysisFailed, String outcome) {
        return switch (outcome) {
            case "delivered" -> analysisFailed ? "analysis_failed_notify_delivered" : "completed_delivered";
            case "partial" -> analysisFailed ? "analysis_failed_notify_partial" : "completed_notification_partial";
            case "failed" -> analysisFailed ? "analysis_failed_notify_failed" : "completed_notification_failed";
            case "skipped" -> analysisFailed ? "analysis_failed_notify_skipped" : "completed_skipped";
            default -> analysisFailed ? ANALYSIS_FAILED_NOTIFY_UNKNOWN : "notification_unknown";
        };
    }

    private void auditAlert(AiInspectReport report, Verdict verdict) {
        if (!"CRITICAL".equals(verdict.severity()) && !"WARNING".equals(verdict.severity())) return;
        try {
            audit.log(report.getCreatedBy(), "account:" + report.getCreatedBy(),
                    "AI_INSPECT_ALERT", "ai_inspect_report", String.valueOf(report.getId()),
                    "severity=" + verdict.severity() + ", coverage=" + verdict.coverage() + ", decision=" + verdict.decision(),
                    "scheduler", "alert");
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_ALERT_AUDIT_FAILED report={}", report.getId());
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
