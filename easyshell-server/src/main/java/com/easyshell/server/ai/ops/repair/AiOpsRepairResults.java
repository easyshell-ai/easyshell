package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Script;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.repository.ScriptRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;

import static com.easyshell.server.ai.ops.repair.AiOpsRepairStore.*;

@Component
@Slf4j
public class AiOpsRepairResults {
    public static LocalDateTime verificationDeadline(LocalDateTime receiptAt) {
        return receiptAt.plusMinutes(30);
    }

    private final AiOpsRepairStore store;
    private final AiOpsRepairService repairs;
    private final AiOpsRepairEvidence evidence;
    private final ScriptRepository scripts;
    private final ApplicationEventPublisher events;
    private final MonitorProbeService monitor;
    private final TransactionTemplate transactions;

    AiOpsRepairResults(AiOpsRepairStore store, AiOpsRepairService repairs, AiOpsRepairEvidence evidence,
                       ScriptRepository scripts, ApplicationEventPublisher events, MonitorProbeService monitor,
                       PlatformTransactionManager manager) {
        this.store = store;
        this.repairs = repairs;
        this.evidence = evidence;
        this.scripts = scripts;
        this.events = events;
        this.monitor = monitor;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** Receipts may arrive late, including after UNKNOWN; execution itself is never replayed. */
    @Scheduled(fixedDelayString = "${easyshell.ai.ops.repair-reconcile-ms:5000}")
    public void reconcile() {
        var ids = store.jdbc.queryForList("""
                SELECT id FROM ai_ops_repair_attempt
                 WHERE state IN ('DISPATCHED','UNKNOWN','VERIFYING')
                 ORDER BY checked_at,id LIMIT 100
                """, Long.class);
        for (long id : ids) {
            try {
                var retest = transactions.execute(tx -> advance(id));
                if (retest != null) retest.probes().forEach(probe ->
                        monitor.requestRetest(probe.id(), probe.version(), retest.receiptAt()));
            } catch (RuntimeException failure) {
                log.warn("AI Ops repair reconciliation deferred for attempt {} ({})", id, failure.getClass().getSimpleName());
                transactions.executeWithoutResult(tx -> recordCheck(id));
            }
        }
    }

    private Retest advance(long id) {
        var attempt = store.attempt(id, true).orElse(null);
        if (attempt == null || !List.of("DISPATCHED", "UNKNOWN", "VERIFYING").contains(attempt.state())) return null;
        var checkedAt = recordCheck(id);
        var receipts = store.receipts(attempt);
        if (receipts.size() != 1) {
            finish(attempt, AiOpsRepairOutcome.State.UNKNOWN, null);
            return null;
        }
        var receipt = receipts.get(0);
        if (!receipt.success()) {
            if ("RESULT".equals(receipt.sendState()) || (receipt.sendState() == null
                    && (receipt.jobStatus() == 3 || receipt.jobStatus() == 4))) {
                finish(attempt, AiOpsRepairOutcome.State.FAILED, receipt);
            } else if (receipt.jobStatus() == 6 || "UNKNOWN".equals(receipt.sendState())) {
                finish(attempt, AiOpsRepairOutcome.State.UNKNOWN, receipt);
            }
            return null;
        }
        LocalDateTime receiptAt = receipt.finishedAt();
        List<AiOpsRepairEvidence.Sample> samples;
        try {
            var scope = repairs.sameScope(attempt, false);
            samples = evidence.checkPostconditions(attempt.binding(), scope, attempt.intent().evidence(), receiptAt);
            // A permissive model-proposed threshold cannot override the original alarm.
            if (!samples.isEmpty() && !repairs.recovered(attempt)) samples = List.of();
        } catch (BusinessException changed) {
            finish(attempt, AiOpsRepairOutcome.State.NOT_VERIFIED, receipt);
            return null;
        }
        if (samples.isEmpty()) {
            if (verificationDeadline(receiptAt).isBefore(checkedAt)) {
                finish(attempt, AiOpsRepairOutcome.State.NOT_VERIFIED, receipt);
                return null;
            }
            if (!"VERIFYING".equals(attempt.state())) {
                store.jdbc.update("UPDATE ai_ops_repair_attempt SET state='VERIFYING',job_id=?,receipt_at=? WHERE id=?",
                        receipt.jobId(), receiptAt, id);
            }
            return new Retest(receiptAt, attempt.intent().evidence().after().stream()
                    .map(predicate -> new RetestProbe(predicate.condition().probeId(), predicate.version()))
                    .distinct().toList());
        }
        var asset = saveAsset(attempt);
        store.jdbc.update("UPDATE ai_ops_repair_attempt SET asset_id=?,after_json=? WHERE id=?",
                asset.id(), store.json(samples), id);
        store.jdbc.update("""
                INSERT INTO ai_ops_repair_experience(origin_attempt_id,verified_attempt_id,scope_kind,title,summary)
                VALUES (?,?,'HOST',?,?)
                """, id, id, attempt.intent().title(), attempt.intent().cause());
        if (attempt.authorizationId() != null && attempt.pendingTask() != null) {
            boolean active = repairs.canActivate(attempt, asset);
            store.jdbc.update("""
                    UPDATE ai_ops_repair_authorization SET state=?,asset_id=?
                     WHERE id=? AND originating_attempt_id=? AND state='PENDING'
                    """, active ? "ACTIVE" : "INACTIVE", asset.id(), attempt.authorizationId(), id);
        }
        finish(attempt, AiOpsRepairOutcome.State.VERIFIED, receipt);
        return null;
    }

    private record RetestProbe(long id, long version) {}
    private record Retest(LocalDateTime receiptAt, List<RetestProbe> probes) {}

    private LocalDateTime recordCheck(long id) {
        var checked = store.jdbc.queryForObject("SELECT CURRENT_TIMESTAMP(6)", LocalDateTime.class);
        store.jdbc.update("UPDATE ai_ops_repair_attempt SET checked_at=? WHERE id=?", checked, id);
        return checked;
    }

    private Asset saveAsset(Attempt attempt) {
        var execution = attempt.intent().execution();
        String json = store.json(execution);
        String executionDigest = sha256(json);
        var previous = store.latestAsset(executionDigest).orElse(null);
        if (previous != null && (execution.scriptId() != null
                || repairs.assetCurrent(attempt.binding().actorId(), previous))) return previous;
        // A fresh approval can rearchive the same bytes after a library edit, without
        // reviving old grants linked to the previous asset and its old library version.
        String digest = previous == null ? executionDigest : sha256(executionDigest + ":" + previous.id());
        store.jdbc.update("""
                INSERT INTO ai_ops_repair_asset(digest,execution_digest,script_id,library_version,execution_json)
                VALUES (?,?,?,?,?)
                 ON DUPLICATE KEY UPDATE digest=digest
                """, digest, executionDigest, execution.scriptId(), execution.libraryVersion(), json);
        var asset = store.lockAsset(digest);
        if (asset.scriptId() != null) return asset;

        var script = new Script();
        script.setName("[AI Ops] " + attempt.intent().title());
        script.setDescription("Verified repair version " + asset.id());
        script.setContent(execution.script());
        script.setScriptType(execution.type());
        script.setCreatedBy(attempt.binding().actorId());
        var saved = scripts.saveAndFlush(script);
        store.jdbc.update("UPDATE ai_ops_repair_asset SET script_id=?,library_version=? WHERE id=? AND script_id IS NULL",
                saved.getId(), saved.getVersion(), asset.id());
        return new Asset(asset.id(), saved.getId(), saved.getVersion(), execution);
    }

    private void finish(Attempt attempt, AiOpsRepairOutcome.State state, Receipt receipt) {
        if (state.name().equals(attempt.state())) return;
        boolean unknown = state == AiOpsRepairOutcome.State.UNKNOWN;
        store.jdbc.update("""
                UPDATE ai_ops_repair_attempt SET state=?,job_id=?,receipt_at=?,active_agent_id=?,active_generation=? WHERE id=?
                """, state.name(), receipt == null ? null : receipt.jobId(), receipt == null ? null : receipt.finishedAt(),
                unknown ? attempt.binding().agentId() : null, unknown ? attempt.binding().generation() : null, attempt.id());
        if ((state == AiOpsRepairOutcome.State.FAILED || state == AiOpsRepairOutcome.State.NOT_VERIFIED)
                && attempt.authorizationId() != null && attempt.pendingTask() != null) {
            store.jdbc.update("""
                    UPDATE ai_ops_repair_authorization SET state='INACTIVE'
                     WHERE id=? AND originating_attempt_id=? AND state='PENDING'
                    """, attempt.authorizationId(), attempt.id());
        }
        var binding = attempt.binding();
        events.publishEvent(new AiOpsRepairOutcome(binding.planId(), binding.incidentId(), attempt.id(), binding.actorId(),
                binding.sessionId(), attempt.dispatchedTask(), state));
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
