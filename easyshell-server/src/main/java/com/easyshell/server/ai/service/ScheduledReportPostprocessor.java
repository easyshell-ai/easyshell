package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiInspectReport;
import com.easyshell.server.ai.model.entity.AiScheduledTask;
import com.easyshell.server.ai.repository.AiInspectReportRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.service.AuditLogService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Claims precede external effects. Interrupted processing and uncertain notifications are never replayed. */
@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduledReportPostprocessor {
    private static final String ANALYSIS_FAILED_NOTIFY_UNKNOWN = "analysis_failed_notify_unknown";
    private static final String READY = """
            postprocess_state='pending' AND status IN ('success','failed') AND execution_task_id IS NOT NULL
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
    private final UserRepository users;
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
        if (jdbc.update("UPDATE ai_inspect_report SET postprocess_state='processing_unknown' WHERE id=? AND "
                + READY, id) != 1) return;
        String phase = "processing_unknown";
        try {
            var report = reports.findById(id).orElseThrow();
            var schedule = ScheduledPostprocessConfig.restore(report.getPostprocessConfigJson());
            boolean analysisFailed = false;
            if (schedule.getAiPrompt() != null && !schedule.getAiPrompt().isBlank()) {
                report.setAiAnalysis(analyze(schedule, report));
                analysisFailed = report.getAiAnalysis() == null;
                if (!analysisFailed) auditAlert(report);
            }
            if (Thread.interrupted()) throw new InterruptedException();
            // Persist the analysis result even if the process stops during delivery.
            String claim = analysisFailed ? ANALYSIS_FAILED_NOTIFY_UNKNOWN : "notification_unknown";
            // A stale detached report must not overwrite a newer claim, outcome or execution binding.
            if (jdbc.update("""
                    UPDATE ai_inspect_report SET postprocess_state=?,ai_analysis=?,updated_at=CURRENT_TIMESTAMP(6)
                    WHERE id=? AND postprocess_state='processing_unknown' AND status=? AND execution_task_id=?
                    """, claim, report.getAiAnalysis(), id, report.getStatus(), report.getExecutionTaskId()) != 1) return;
            phase = claim;
            String outcome = notifier.notifyWithOutcome(schedule, report, schedule.getNotifyStrategy(),
                    schedule.getNotifyChannels() == null ? List.of() : Arrays.stream(schedule.getNotifyChannels().split(","))
                            .map(String::trim).filter(value -> !value.isEmpty()).toList());
            finish(id, phase, outcomeState(analysisFailed, outcome));
        } catch (InterruptedException interrupted) {
            try {
                finish(id, phase, "failed_unknown");
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (RuntimeException failure) {
            if (!ANALYSIS_FAILED_NOTIFY_UNKNOWN.equals(phase)) finish(id, phase, "failed_unknown");
        }
    }

    private String analyze(AiScheduledTask schedule, AiInspectReport report) throws InterruptedException {
        if (report.getScriptOutput() == null) return null;
        String output = filter.filter(report.getScriptOutput());
        String prompt = filter.filter(schedule.getAiPrompt()) + "\n\n" + output.substring(0, Math.min(output.length(), 8000));
        String result;
        try {
            result = models.call(schedule, prompt, 180);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (ExecutionException | TimeoutException | RuntimeException failure) {
            log.warn("SCHEDULE_ANALYSIS_FAILED report={} error={}", report.getId(), failure.getClass().getSimpleName());
            return null;
        }
        return result == null || result.isBlank() ? null : filter.filter(result);
    }

    private static String outcomeState(boolean analysisFailed, String outcome) {
        return switch (outcome) {
            case "delivered" -> analysisFailed ? "analysis_failed_notify_delivered" : "completed_delivered";
            case "partial" -> analysisFailed ? "analysis_failed_notify_partial" : "completed_notification_partial";
            case "failed" -> analysisFailed ? "analysis_failed_notify_failed" : "completed_notification_failed";
            case "skipped" -> analysisFailed ? "analysis_failed_notify_skipped" : "completed_skipped";
            default -> analysisFailed ? ANALYSIS_FAILED_NOTIFY_UNKNOWN : "notification_unknown";
        };
    }

    private void finish(long id, String phase, String state) {
        jdbc.update("""
                UPDATE ai_inspect_report SET postprocess_state=?,updated_at=CURRENT_TIMESTAMP(6)
                WHERE id=? AND postprocess_state=?
                """, state, id, phase);
    }

    private void auditAlert(AiInspectReport report) {
        String text = report.getAiAnalysis() == null ? "" : report.getAiAnalysis().toLowerCase(Locale.ROOT);
        if (List.of("critical", "严重", "fatal", "out of memory", "disk full", "vulnerability", "service down")
                .stream().noneMatch(text::contains)) return;
        try {
            var actor = users.findById(report.getCreatedBy()).orElse(null);
            audit.log(report.getCreatedBy(), actor == null ? "account:" + report.getCreatedBy() : actor.getUsername(),
                    "AI_INSPECT_ALERT", "ai_inspect_report", String.valueOf(report.getId()),
                    "Critical inspection finding", "scheduler", "alert");
        } catch (RuntimeException failure) {
            log.warn("SCHEDULE_ALERT_AUDIT_FAILED report={}", report.getId());
        }
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
