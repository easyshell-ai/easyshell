package com.easyshell.server.ai.ops;

import com.easyshell.server.monitor.service.MonitorRunCompleted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Component
class MonitorTriggerEngine {
    private static final Logger log = LoggerFactory.getLogger(MonitorTriggerEngine.class);
    private static final int PROBES_PER_SWEEP = 16;
    private static final int MAX_HINTS = 256;
    private final AiOpsStore store;
    private final TransactionTemplate transactions;
    private final NamedParameterJdbcTemplate queries;
    private final Set<Long> hints = new LinkedHashSet<>();

    MonitorTriggerEngine(AiOpsStore store, TransactionTemplate transactions) {
        this.store = store;
        this.queries = new NamedParameterJdbcTemplate(store.jdbc);
        // The probe serializes this source. Avoid MySQL gap locks across unrelated probes.
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactions.getTransactionManager()), transactions);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    record Payload(AiOpsModels.Evidence evidence, long planVersion, long wakeVersion, long collectionRevision) {}

    /** The publisher still owns the probe lock. Retention must see this marker before trimming raw history. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void completed(MonitorRunCompleted event) {
        int marked = store.jdbc.update("""
                UPDATE monitor_probe_run SET evaluation_state='PENDING',evaluate_after=CURRENT_TIMESTAMP(6),reading_valid=?
                WHERE id=? AND probe_id=? AND probe_version=? AND status<>'RUNNING' AND evaluation_state IS NULL
                    AND EXISTS (
                        SELECT 1 FROM monitor_probe p JOIN monitor_trigger t ON t.probe_id=p.id
                        WHERE p.id=monitor_probe_run.probe_id AND p.collection_revision=monitor_probe_run.collection_revision
                            AND p.enabled=TRUE AND p.retired_at IS NULL AND p.managed=FALSE
                            AND (p.kind<>'SHELL' OR p.consume_shell_version=p.collection_revision)
                            AND p.trigger_cutover_run_id<monitor_probe_run.id
                            AND t.owner_id=p.created_by AND t.collection_revision=p.collection_revision
                            AND t.enabled=TRUE AND t.retired=FALSE AND t.after_run_id<monitor_probe_run.id
                            AND t.last_run_id<monitor_probe_run.id)
                """, event.readingValid(), event.runId(), event.probeId(), event.probeVersion());
        if (marked != 0 && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    hint(event.probeId());
                }
            });
        }
    }

    private void hint(long probeId) {
        synchronized (hints) {
            if (hints.size() < MAX_HINTS) hints.add(probeId);
        }
    }

    @Scheduled(fixedDelay = 500)
    public void drainHints() {
        List<Long> probes;
        synchronized (hints) {
            if (hints.isEmpty()) return;
            probes = hints.stream().limit(PROBES_PER_SWEEP).toList();
            hints.removeAll(probes);
        }
        probes.forEach(this::evaluate);
    }

    /** Select only queue heads. A deferred failure must not fill every sweep with its younger siblings. */
    @Scheduled(fixedDelayString = "${easyshell.monitor.evaluation-ms:5000}", initialDelay = 5000)
    public void sweep() {
        var probes = store.jdbc.queryForList("""
                SELECT r.probe_id FROM monitor_probe_run r
                WHERE r.evaluation_state IN ('PENDING','FAILED') AND r.evaluate_after<=CURRENT_TIMESTAMP(6)
                    AND NOT EXISTS (SELECT 1 FROM monitor_probe_run older WHERE older.probe_id=r.probe_id
                        AND older.evaluation_state IN ('PENDING','FAILED') AND older.id<r.id)
                    AND NOT EXISTS (SELECT 1 FROM monitor_probe_run active_run WHERE active_run.probe_id=r.probe_id
                        AND active_run.status='RUNNING' AND active_run.id<r.id)
                ORDER BY r.evaluate_after,r.id LIMIT ?
                """, Long.class, PROBES_PER_SWEEP);
        probes.forEach(this::evaluate);
    }

    void evaluate(long probeId) {
        var batch = new MonitorTriggerBatch(store, queries, probeId);
        try {
            if (Boolean.TRUE.equals(transactions.execute(status -> batch.evaluate()))) hint(probeId);
        } catch (RuntimeException failure) {
            // Record the retry only after the entire batch (including its outbox) has rolled back.
            try {
                transactions.executeWithoutResult(status -> batch.backoff());
            } catch (RuntimeException retryFailure) {
                failure.addSuppressed(retryFailure);
            }
            log.warn("MONITOR_TRIGGER_EVALUATION_FAILED probe={}", probeId, failure);
        }
    }
}
