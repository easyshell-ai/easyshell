package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.ops.OpsAdmissionBusy;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Outcome;
import com.easyshell.server.service.JobSendLedger;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** A hint is never evidence. Only the retained binding and the authoritative send ledger can settle a run. */
@Component
public class MonitorShellReconciler {
    private static final Logger log = LoggerFactory.getLogger(MonitorShellReconciler.class);
    private static final int BATCH = 12;
    private static final String DUE = String.join(" UNION ALL ", Collections.nCopies(4, """
            (SELECT id,dispatch_state FROM monitor_probe_run
             WHERE dispatch_state=? AND next_check_at<=CURRENT_TIMESTAMP(6)
             ORDER BY next_check_at,id LIMIT ?)
            """));
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ObjectProvider<MonitorProbeService> probes;
    private final ObjectProvider<JobSendLedger> ledger;
    private final ArrayBlockingQueue<String> hints = new ArrayBlockingQueue<>(256);
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), task -> {
                Thread thread = new Thread(task, "monitor-shell-receipt");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    public MonitorShellReconciler(JdbcTemplate jdbc, ObjectProvider<MonitorProbeService> probes,
                                  ObjectProvider<JobSendLedger> ledger) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.probes = probes;
        this.ledger = ledger;
    }

    /** No database access, parsing, or synchronous listeners on the agent connection thread. */
    public void receiptCommitted(String jobId) {
        if (hints.offer(jobId)) wake();
    }

    private void wake() {
        if (!draining.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                drain();
            } catch (RuntimeException failure) {
                log.warn("MONITOR_RECEIPT_HINT_FAILED", failure);
            } finally {
                draining.set(false);
                if (!hints.isEmpty()) wake();
            }
        });
    }

    private void drain() {
        var jobs = new ArrayList<String>(BATCH);
        if (hints.drainTo(jobs, BATCH) > 0) {
            reconcile("d.job_id IN (:ids)", jobs);
        }
    }

    @Scheduled(fixedDelay = 3000)
    void tick() {
        if (!sweeping.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                sweep();
            } catch (RuntimeException failure) {
                log.warn("MONITOR_RECEIPT_SWEEP_FAILED", failure);
            } finally {
                sweeping.set(false);
            }
        });
    }

    /** Separate indexed budgets prevent a backlog of unknown sends from starving new work. */
    public void sweep() {
        var pending = new ArrayList<Long>();
        var legacy = new ArrayList<Long>();
        jdbc.query(DUE, rs -> {
            var ids = "LEGACY".equals(rs.getString("dispatch_state")) ? legacy : pending;
            ids.add(rs.getLong("id"));
        }, "BOUND", BATCH, "UNBOUND", BATCH, "UNKNOWN", BATCH, "LEGACY", BATCH);
        // Only the candidate IDs are combined. Keep the original cap on materialized outputs.
        for (int i = 0; i < pending.size(); i += BATCH) {
            reconcile("r.id IN (:ids)", pending.subList(i, Math.min(i + BATCH, pending.size())));
        }
        releaseLegacy(legacy);
    }

    // Legacy bindings lack a run key. Resolve the freeze only after *all* matching jobs have definitive
    // evidence. Never attribute one of those measurements to a guessed run.
    private void releaseLegacy(List<Long> ids) {
        for (long id : ids) {
            if (jdbc.update("""
                    UPDATE monitor_probe_run SET dispatch_state='SETTLED',next_check_at=NULL,status='UNKNOWN',
                        error_code='LEGACY_RESULT_UNATTRIBUTED',finished_at=CURRENT_TIMESTAMP(6),lease_until=NULL
                    WHERE id=? AND dispatch_state='LEGACY' AND EXISTS (
                        SELECT 1 FROM monitor_probe_dispatch d JOIN job_send_attempt a ON a.task_id=d.task_id
                        WHERE d.run_id IS NULL AND d.evidence_ref LIKE CONCAT('monitor_probe:',monitor_probe_run.probe_id,':%')
                        AND a.state='RESULT')
                    AND NOT EXISTS (
                        SELECT 1 FROM monitor_probe_dispatch d JOIN task t ON t.id=d.task_id
                        LEFT JOIN job j ON j.task_id=d.task_id
                        LEFT JOIN job_send_attempt a ON a.job_id=j.id
                        WHERE d.run_id IS NULL AND d.evidence_ref LIKE CONCAT('monitor_probe:',monitor_probe_run.probe_id,':%')
                        AND (j.id IS NULL OR t.status=7 OR j.status IN (0,1,6) OR a.state IN ('UNKNOWN','SEND_STARTED')))
                    """, id) == 0) {
                jdbc.update("""
                        UPDATE monitor_probe_run SET next_check_at=TIMESTAMPADD(MINUTE,5,CURRENT_TIMESTAMP(6))
                        WHERE id=? AND dispatch_state='LEGACY'
                        """, id);
            }
        }
    }

    private void reconcile(String filter, List<?> ids) {
        // Never lock Job after locking the probe. Terminal ledger results and target identities are immutable.
        var rows = named.query("""
                SELECT r.id,r.probe_id,r.probe_version,r.collection_revision,r.started_at,r.dispatch_state,
                       r.dispatch_actor_id,r.dispatch_agent_id,r.dispatch_generation,r.dispatch_timeout,
                       r.send_deadline,r.result_deadline,CURRENT_TIMESTAMP(6) AS db_now,r.bound_task_id,
                       d.evidence_ref,d.task_id,d.job_id,t.status AS task_status,j.status AS job_status,
                       a.state,a.started_at AS sent_at,a.finished_at,a.result_status,a.result_exit_code,j.exit_code,
                       CASE WHEN a.state='RESULT' THEN a.result_output END AS result_output,
                       CASE WHEN a.state='RESULT' THEN t.script_content END AS script_content,
                       CASE WHEN d.task_id=r.bound_task_id AND d.send_deadline=r.send_deadline
                         AND d.agent_id=r.dispatch_agent_id AND d.generation=r.dispatch_generation
                         AND t.source='monitor_probe' AND t.script_type='shell' AND t.total_count=1
                         AND t.created_by=r.dispatch_actor_id AND t.timeout_seconds=r.dispatch_timeout
                         AND j.task_id=d.task_id AND j.agent_id=d.agent_id AND j.target_generation=d.generation
                         AND NOT EXISTS (SELECT 1 FROM job other WHERE other.task_id=d.task_id AND other.id<>d.job_id)
                         AND (a.job_id IS NULL OR (a.task_id=d.task_id AND a.agent_id=d.agent_id
                             AND a.generation=d.generation AND (j.bound_required=FALSE OR a.auth_kind='BOUND')))
                         THEN TRUE ELSE FALSE END AS exact_binding
                FROM monitor_probe_run r LEFT JOIN monitor_probe_dispatch d ON d.run_id=r.id
                LEFT JOIN task t ON t.id=d.task_id LEFT JOIN job j ON j.id=d.job_id
                LEFT JOIN job_send_attempt a ON a.job_id=d.job_id
                WHERE r.status='RUNNING' AND r.dispatch_state IN ('UNBOUND','BOUND','UNKNOWN') AND
                """ + filter, Map.of("ids", ids), (rs, n) -> new Receipt(rs));
        for (Receipt row : rows) {
            try {
                check(row);
            } catch (OpsAdmissionBusy busy) {
                defer(row, "OPS_ADMISSION_BUSY", 1, false);
            } catch (RuntimeException failure) {
                log.warn("MONITOR_RECONCILE_FAILED run={}", row.id(), failure);
                defer(row, "RECONCILE_FAILED", 15, false);
            }
        }
    }

    private void check(Receipt row) {
        if (row.unbound()) {
            if (!row.now().isBefore(row.sendDeadline()) && row.boundTask() == null && row.taskId() == null) {
                finish(row, invalid("NOT_DISPATCHED"));
            }
            return;
        }
        if (!row.exact()) {
            defer(row, "BINDING_UNKNOWN", 60, true);
            return;
        }
        if ("RESULT".equals(row.state())) {
            finish(row, row.resultFailure());
            return;
        }
        if (row.state() == null && row.taskStatus() != 7) {
            if (row.jobStatus() == 0 && !row.now().isBefore(row.sendDeadline())
                    && ledger.getObject().expireUnsentMonitor(row.jobId(), row.id())) {
                finish(row, invalid("SEND_DEADLINE_EXPIRED"));
                return;
            }
            if (row.jobStatus() == 3 || row.jobStatus() == 4 || row.jobStatus() == 5) {
                finish(row, new Outcome("FAILED", "Monitor job was not sent", "NOT_SENT", Map.of()));
                return;
            }
        }
        boolean unknown = row.jobStatus() == 6 || row.taskStatus() == 7 || "UNKNOWN".equals(row.state())
                || !row.now().isBefore(row.resultDeadline());
        if (unknown) {
            defer(row, "SEND_UNKNOWN", 60, true);
        } else {
            // Normal receipts wake us immediately. The fallback only checks at the next relevant horizon.
            var horizon = row.state() == null ? row.sendDeadline() : row.resultDeadline();
            jdbc.update("""
                    UPDATE monitor_probe_run SET next_check_at=? WHERE id=? AND dispatch_state='BOUND'
                    """, horizon.isAfter(row.now()) ? horizon : row.now().plusSeconds(5), row.id());
        }
    }

    private void defer(Receipt row, String code, int seconds, boolean unknown) {
        jdbc.update("""
                UPDATE monitor_probe_run SET next_check_at=?,error_code=?,dispatch_state=?
                WHERE id=? AND dispatch_state=? AND status='RUNNING'
                """, row.now().plusSeconds(seconds), code, unknown ? "UNKNOWN" : row.dispatchState(),
                row.id(), row.dispatchState());
    }

    private void finish(Receipt row, Outcome failure) {
        probes.getObject().settleShell(row, failure);
    }

    static Outcome invalid(String code) {
        return new Outcome("UNKNOWN", "Monitor result unavailable", code, Map.of());
    }

    record Receipt(long id, long probeId, long version, long revision, LocalDateTime started,
                   String dispatchState, long actor, String agent, long generation, int timeout,
                   LocalDateTime sendDeadline, LocalDateTime resultDeadline, LocalDateTime now,
                   String boundTask, String ref, String taskId, String jobId, int taskStatus, int jobStatus,
                   String state, LocalDateTime sentAt, LocalDateTime finishedAt, int resultStatus,
                   Integer exitCode, Integer jobExitCode, String output, String script, boolean exact) {
        Receipt(ResultSet rs) throws SQLException {
            this(rs.getLong("id"), rs.getLong("probe_id"), rs.getLong("probe_version"),
                    rs.getLong("collection_revision"), time(rs, "started_at"), rs.getString("dispatch_state"),
                    rs.getLong("dispatch_actor_id"), rs.getString("dispatch_agent_id"), rs.getLong("dispatch_generation"),
                    rs.getInt("dispatch_timeout"), time(rs, "send_deadline"), time(rs, "result_deadline"),
                    time(rs, "db_now"), rs.getString("bound_task_id"), rs.getString("evidence_ref"),
                    rs.getString("task_id"), rs.getString("job_id"), rs.getInt("task_status"), rs.getInt("job_status"),
                    rs.getString("state"), time(rs, "sent_at"), time(rs, "finished_at"), rs.getInt("result_status"),
                    rs.getObject("result_exit_code", Integer.class), rs.getObject("exit_code", Integer.class),
                    rs.getString("result_output"),
                    rs.getString("script_content"), rs.getBoolean("exact_binding"));
        }

        private static LocalDateTime time(ResultSet rs, String field) throws SQLException {
            return rs.getObject(field, LocalDateTime.class);
        }

        boolean unbound() { return "UNBOUND".equals(dispatchState); }

        boolean matches(MonitorProbe probe) {
            return "SHELL".equals(probe.getKind()) && probe.getRetiredAt() == null
                    && probe.getVersion() == version && probe.getCollectionRevision() == revision
                    && Objects.equals(probe.getCreatedBy(), actor) && Objects.equals(probe.getTargetAgentId(), agent)
                    && Objects.equals(probe.getTargetGeneration(), generation)
                    && Math.max(5, probe.getTimeoutSeconds()) == timeout
                    && (unbound() || MonitorProbeEvidenceVerifier.reference(probe, id).equals(ref))
                    && (!"RESULT".equals(state) || Objects.equals(probe.getScriptContent(), script));
        }

        Outcome resultFailure() {
            if (sentAt == null || finishedAt == null || sentAt.isBefore(started) || !sentAt.isBefore(sendDeadline)
                    || finishedAt.isBefore(sentAt) || finishedAt.isAfter(resultDeadline)) return invalid("LATE_RESULT");
            if (resultStatus != jobStatus || taskStatus == 7 || jobStatus == 6
                    || !Objects.equals(jobExitCode, exitCode)) return invalid("JOB_CONFLICT");
            if (resultStatus != 2 || taskStatus != 2) {
                return new Outcome("FAILED", "Monitor task failed", "TASK_" + jobStatus, Map.of());
            }
            if (!Objects.equals(exitCode, 0)) {
                return new Outcome("FAILED", "Collector did not report exit code zero", "EXIT_CODE", Map.of());
            }
            return null;
        }
    }

    @PreDestroy
    void shutdown() { worker.shutdownNow(); }
}
