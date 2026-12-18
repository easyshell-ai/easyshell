package com.easyshell.server.service;

import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.monitor.service.MonitorDispatchGuard;
import com.easyshell.server.monitor.service.MonitorShellReconciler;
import com.easyshell.server.service.impl.TaskCounterService;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ScheduledDispatchWaves;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Durable send boundary. SEND_STARTED/UNKNOWN are never sendable again. */
@Service
public class JobSendLedger {
    public static final int UNKNOWN = 6;
    private final JdbcTemplate jdbc;
    private final TaskCounterService counters;
    private final TransactionTemplate independent;
    private final TransactionTemplate joinedReceipt;
    private SensitiveDataFilter sensitiveDataFilter = new SensitiveDataFilter();
    private AgentConnectionFence connectionFence;
    private AuditLogService audit;
    private TaskDispatchQueue dispatchQueue;
    private final DispatchProvenanceCodec provenance = new DispatchProvenanceCodec();
    private AiOpsRepairService opsRepairs;
    private AiOpsIncidentContext opsIncidents;
    private MonitorDispatchGuard monitorDispatch;
    private MonitorShellReconciler shellReconciler;
    private ScheduledDispatchWaves scheduledWaves;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setScheduledWaves(ScheduledDispatchWaves waves) { this.scheduledWaves = waves; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMonitorDispatch(MonitorDispatchGuard guard) {
        this.monitorDispatch = guard;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setShellReconciler(MonitorShellReconciler reconciler) {
        this.shellReconciler = reconciler;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsRepairs(@org.springframework.context.annotation.Lazy AiOpsRepairService opsRepairs) {
        this.opsRepairs = opsRepairs;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOpsIncidents(AiOpsIncidentContext incidents) { this.opsIncidents = incidents; }

    @org.springframework.beans.factory.annotation.Autowired
    public void setAuditLogService(AuditLogService audit) { this.audit = audit; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDispatchQueue(TaskDispatchQueue dispatchQueue) { this.dispatchQueue = dispatchQueue; }
    private com.easyshell.server.security.JwtUtils jwt;
    private com.easyshell.server.security.AgentCredentialGenerationValidator credentials;

    @org.springframework.beans.factory.annotation.Autowired
    public void setResultProtocol(SensitiveDataFilter filter, AgentConnectionFence fence,
                                  com.easyshell.server.security.JwtUtils jwt,
                                  com.easyshell.server.security.AgentCredentialGenerationValidator credentials) {
        this.sensitiveDataFilter = filter;
        this.connectionFence = fence;
        this.jwt = jwt;
        this.credentials = credentials;
    }

    public static final int MAX_RESULT_LENGTH = 1_000_000;
    private static final SafeOutput CLIPPED = new SafeOutput("[SYSTEM] Output exceeded limit", "TRUNCATED");

    private record SafeOutput(String text, String coverage) {}

    public String safeOutput(String output) {
        return sanitizeOutput(output, null).text();
    }

    private SafeOutput sanitizeOutput(String output, String reportedCoverage) {
        // Reject oversize input as a whole before parsing/filtering so truncation cannot split a
        // private-key block and expose its tail. Kept output is always filtered by the one filter.
        if (output != null && output.length() > MAX_RESULT_LENGTH) return CLIPPED;
        var evidence = sensitiveDataFilter.evidence(output);
        String safe = evidence.text();
        if (safe != null && safe.length() > MAX_RESULT_LENGTH) return CLIPPED;
        if ("TRUNCATED".equals(reportedCoverage)) return new SafeOutput(safe, "TRUNCATED");
        // Legacy agents may send a diagnostic in place of output. Only explicit
        // proof and a retained body can establish completeness.
        boolean complete = "COMPLETE".equals(reportedCoverage) && evidence.retained();
        return new SafeOutput(safe, complete ? "COMPLETE" : "MISSING");
    }

    /** Must be called BEFORE acquiring job/task locks. Never trust a payload's agent/generation.
     * Returns false for rejected evidence; callers must not fall back to a legacy result writer. */
    public boolean resultHttp(JobResultRequest result, String agentId) {
        if (!validResult(result, agentId)) return false;
        var receipt = sanitizeResult(result);
        return withHttpCredential(agentId, (generation, kind) -> reconcile(receipt, agentId, generation, null, kind));
    }

    /** Logs are accepted only for the original durable send, never for an unclaimed/pending job.
     * The callback runs after validation, inside the job transaction and identity fence. */
    public boolean logHttp(String jobId, String agentId, String line, java.util.function.Consumer<String> appendSafeLog) {
        if (jobId == null || jobId.isBlank() || line == null || appendSafeLog == null) return false;
        String safeLine = safeOutput(line);
        return withHttpCredential(agentId, (generation, kind) -> Boolean.TRUE.equals(joinedReceipt.execute(tx -> {
            var matches = jdbc.query("SELECT agent_id,target_generation,bound_required,status FROM job WHERE id = ? FOR UPDATE",
                    (rs, n) -> new LogJob(rs.getString(1), rs.getObject(2, Long.class), rs.getBoolean(3), rs.getInt(4)), jobId);
            if (matches.size() != 1) return false;
            LogJob job = matches.get(0);
            if (!agentId.equals(job.agentId()) || !Objects.equals(generation, job.generation())
                    || (job.boundRequired() && !"BOUND".equals(kind)) || (job.status() != 1 && job.status() != UNKNOWN)) return false;
            var attempts = jdbc.query("SELECT agent_id,generation,auth_kind FROM job_send_attempt WHERE job_id = ? AND state IN ('SEND_STARTED','UNKNOWN') FOR UPDATE",
                    (rs, n) -> new LogAttempt(rs.getString(1), rs.getLong(2), rs.getString(3)), jobId);
            if (attempts.size() != 1 || !agentId.equals(attempts.get(0).agentId())
                    || generation != attempts.get(0).generation() || !kind.equals(attempts.get(0).kind())) return false;
            appendSafeLog.accept(safeLine);
            return true;
        })));
    }

    private record LogJob(String agentId, Long generation, boolean boundRequired, int status) {}
    private record LogAttempt(String agentId, long generation, String kind) {}

    private boolean withHttpCredential(String agentId, java.util.function.BiPredicate<Long, String> action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            // An outer transaction could already hold a job/identity row. Suspending it and
            // reacquiring that row on another connection would self-deadlock.
            throw new IllegalStateException("HTTP result protocol must enter before a transaction");
        }
        if (!(org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attributes)) return false;
        String header = attributes.getRequest().getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) return false;
        String token = header.substring(7);
        try {
            return Boolean.TRUE.equals(connectionFence.withReceiptIdentity(agentId, identity -> {
                if (!identity.active()) return false;
                var claims = jwt.parseToken(token);
                if (!agentId.equals(claims.getSubject()) || claims.getExpiration() == null
                        || !claims.getExpiration().toInstant().isAfter(java.time.Instant.now())) return false;
                String kind;
                if (com.easyshell.server.security.AgentCredentialGenerationValidator.TOKEN_TYPE_BOUND_AGENT.equals(claims.get("type"))) {
                    var credential = credentials.validate(token).orElse(null);
                    if (credential == null || !agentId.equals(credential.agentId()) || credential.generation() != identity.generation()) return false;
                    kind = "BOUND";
                } else if (com.easyshell.server.security.JwtUtils.TOKEN_TYPE_AGENT.equals(claims.get("type"))) {
                    Object generation = claims.get(com.easyshell.server.security.AgentCredentialGenerationValidator.GENERATION_CLAIM);
                    boolean current = generation == null
                            ? identity.generation() == 1 && claims.getIssuedAt() != null
                                && claims.getIssuedAt().toInstant().isBefore(credentials.legacyTokenCutoff())
                            : (generation instanceof Integer || generation instanceof Long)
                                && ((Number) generation).longValue() == identity.generation();
                    if (!current || !credentials.permitsLegacyLocked(agentId)) return false;
                    kind = "LEGACY";
                } else return false;
                return action.test(identity.generation(), kind);
            }));
        } catch (io.jsonwebtoken.JwtException | IllegalArgumentException rejected) {
            return false;
        }
    }

    public JobSendLedger(JdbcTemplate jdbc, TaskCounterService counters, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.counters = counters;
        independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // Job snapshot triggers read the parent Task during a Job update. MySQL's default
        // isolation takes shared locks for those reads, then two results can deadlock
        // upgrading the same Task row for the counter. Keep the explicit identity/job/attempt
        // locking reads; let the trigger's immutable snapshot checks use committed versions.
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        joinedReceipt = new TransactionTemplate(transactions);
        // Join the explicitly READ_COMMITTED identity transaction, marking it rollback-only
        // on failure even when the caller catches an exception while handling a WS frame.
        joinedReceipt.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }

    /** Called under identity + connection latch. Commits BEFORE the socket is touched.
     * This independent transaction never acquires the identity lock. */
    public String start(String jobId, String agentId, long generation, String connectionId,
                        String authKind, boolean boundRequired, int timeoutSeconds) {
        return independent.execute(tx -> {
            var candidates = jdbc.query("SELECT task_id FROM job WHERE id = ? AND agent_id = ? AND target_generation = ? AND bound_required = ? AND status = 0 FOR UPDATE",
                    (rs, n) -> rs.getString(1), jobId, agentId, generation, boundRequired);
            if (candidates.size() != 1) return null;
            if (!jdbc.queryForList("SELECT job_id FROM job_send_attempt WHERE job_id = ? FOR UPDATE", jobId).isEmpty()) return null;
            if (boundRequired && !"BOUND".equals(authKind)) return null;
            String taskId = candidates.get(0);
            if (!allowOperationsSend(taskId, agentId, generation)) return null;
            if (monitorDispatch == null) {
                if (!jdbc.queryForList("SELECT id FROM task WHERE id=? AND source=?", taskId,
                        MonitorDispatchGuard.SOURCE).isEmpty()) return null;
            } else if (!monitorDispatch.allowSend(taskId, jobId, agentId, generation, timeoutSeconds)) return null;
            if (scheduledWaves == null) {
                if (scheduled(taskId)) return null;
            } else if (!scheduledWaves.allowSend(taskId, jobId, agentId, generation, timeoutSeconds)) return null;
            String attempt = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO job_send_attempt(job_id,attempt_id,task_id,agent_id,generation,connection_id,auth_kind,
                        state,started_at,lease_until)
                    VALUES(?,?,?,?,?,?,?,'SEND_STARTED',CURRENT_TIMESTAMP(6),TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))
                    """, jobId, attempt, taskId, agentId, generation, connectionId, authKind,
                    Math.max(1L, timeoutSeconds) + 60L);
            if (jdbc.update("UPDATE job SET status=1,started_at=CURRENT_TIMESTAMP(6) WHERE id=? AND status=0", jobId) != 1) {
                throw new IllegalStateException("Send claim lost");
            }
            return attempt;
        });
    }

    private record TaskOrigin(String source, Long actor, String proof) {}

    private boolean allowOperationsSend(String taskId, String agentId, long generation) {
        // Approval updates the visible source. The immutable dispatch proof still identifies the incident.
        var rows = jdbc.query("SELECT source,created_by,provenance_json FROM task WHERE id=?",
                (r, n) -> new TaskOrigin(r.getString(1), r.getObject(2, Long.class), r.getString(3)), taskId);
        if (rows.size() != 1) return false;
        var task = rows.get(0);
        if (task.proof() != null) {
            DispatchProvenance frozen;
            try {
                frozen = provenance.decode(task.proof());
            } catch (IllegalArgumentException invalid) {
                return false;
            }
            if (frozen.incident() != null && (opsIncidents == null || !frozen.actorUserId().equals(task.actor())
                    || !opsIncidents.permitsTaskSend(frozen, agentId, generation))) return false;
        }
        return !AiOpsRepairService.SOURCE.equals(task.source())
                || opsRepairs != null && opsRepairs.allowRepairSend(taskId, agentId, generation);
    }

    public boolean hasAttempt(String jobId) {
        return Boolean.TRUE.equals(independent.execute(tx -> !jdbc.queryForList(
                "SELECT job_id FROM job_send_attempt WHERE job_id = ?", jobId).isEmpty()));
    }

    private boolean scheduled(String taskId) {
        return !jdbc.queryForList("SELECT id FROM task WHERE id=? AND source=?", taskId,
                ScheduledDispatchWaves.SOURCE).isEmpty();
    }

    /** Compete with start() for the job before touching the parent task. Never acquire the probe here. */
    public boolean expireUnsentMonitor(String jobId, long runId) {
        return Boolean.TRUE.equals(independent.execute(tx -> {
            var pending = jdbc.queryForList("SELECT task_id FROM job WHERE id=? AND status=0 FOR UPDATE",
                    String.class, jobId);
            return pending.size() == 1 && expireLockedMonitor(jobId, runId);
        }));
    }

    private boolean expireLockedMonitor(String jobId, Long runId) {
        var expired = jdbc.queryForList("""
                SELECT task_id FROM monitor_probe_dispatch
                WHERE job_id=? AND run_id=COALESCE(?,run_id) AND send_deadline<=CURRENT_TIMESTAMP(6)
                """, String.class, jobId, runId);
        if (expired.size() != 1) return false;
        var job = new Job();
        job.setId(jobId);
        job.setTaskId(expired.get(0));
        return counters.failPendingDispatch(job, 4, "Monitor dispatch deadline expired");
    }

    public void unknown(String jobId) {
        independent.executeWithoutResult(tx -> markUnknown(jobId));
    }

    private void markUnknown(String jobId) {
        var states = jdbc.query("SELECT status,task_id,target_generation FROM job WHERE id = ? FOR UPDATE",
                (rs, n) -> new PendingJob(rs.getInt(1), rs.getString(2), rs.getObject(3, Long.class)), jobId);
        // A scan/disconnect hint may race a final result. Never rewrite terminal evidence.
        if (states.size() != 1 || !List.of(0, 1, UNKNOWN).contains(states.get(0).status())) return;
        var job = states.get(0);
        // A held job has no sending identity. Only the wave owner/expiry path may settle it.
        if (job.status() == 0 && job.generation() != null && scheduled(job.taskId())
                && jdbc.queryForList("SELECT job_id FROM job_send_attempt WHERE job_id=?", jobId).isEmpty()) return;
        jdbc.update("UPDATE job_send_attempt SET state = 'UNKNOWN' WHERE job_id = ? AND state = 'SEND_STARTED'", jobId);
        // No failed counter or finished_at: remote execution remains unresolved.
        jdbc.update("UPDATE job SET status = 6 WHERE id = ? AND status IN (0,1)", jobId);
        jdbc.update("UPDATE task SET status = 7 WHERE id IN (SELECT task_id FROM job WHERE id = ? AND status = 6) AND status = 1", jobId);
    }

    /** Exact-connection sends plus historical in-flight jobs with no sending identity.
     * Historical jobs become uncertain; this does not attribute them to this connection. */
    public void disconnected(String agentId, String connectionId) {
        List<String> ids = independent.execute(tx -> jdbc.query(
                    "SELECT j.id FROM job j WHERE j.agent_id = ? AND ((j.target_generation IS NULL AND j.status IN (0,1))"
                            + " OR EXISTS (SELECT 1 FROM job_send_attempt a WHERE a.job_id=j.id AND a.connection_id=? AND a.state='SEND_STARTED')) ORDER BY j.id",
                    (rs, n) -> rs.getString(1), agentId, connectionId));
        if (ids != null) ids.forEach(this::unknown);
    }

    public boolean owns(String jobId, String agentId, long generation, String connectionId) {
        return Boolean.TRUE.equals(receiptTransaction().execute(tx -> !jdbc.queryForList(
                "SELECT job_id FROM job_send_attempt WHERE job_id = ? AND agent_id = ? AND generation = ? AND connection_id = ? AND state IN ('SEND_STARTED','UNKNOWN')",
                jobId, agentId, generation, connectionId).isEmpty()));
    }

    /** Authenticated evidence reconciles UNKNOWN once; late local-terminal evidence is retained. */
    public boolean result(JobResultRequest result, String agentId, long generation, String connectionId) {
        if (!validResult(result, agentId)) return false;
        return reconcile(sanitizeResult(result), agentId, generation, connectionId, null);
    }

    private static boolean validResult(JobResultRequest result, String agentId) {
        if (result == null || result.getJobId() == null || agentId == null) return false;
        Integer status = result.getStatus();
        return status != null && (status == 2 || status == 3 || status == 4);
    }

    private ResultReceipt sanitizeResult(JobResultRequest result) {
        // Filter before locking the job and attempt. Invalid structured payloads
        // are recorded as absent without changing the execution result.
        return new ResultReceipt(result.getJobId(), result.getStatus(), result.getExitCode(),
                sanitizeOutput(result.getOutput(), result.getOutputCoverage()),
                SecurityResultPayload.sanitize(result.getResultPayload(), sensitiveDataFilter));
    }

    private TransactionTemplate receiptTransaction() {
        return connectionFence != null && connectionFence.receiptHeldByCurrentThread() ? joinedReceipt : independent;
    }

    private boolean reconcile(ResultReceipt result, String agentId, long generation, String connectionId, String httpAuthKind) {
        var transaction = receiptTransaction();
        boolean recorded = Boolean.TRUE.equals(transaction.execute(tx -> {
            var reportedJobs = jdbc.query("SELECT task_id,agent_id,target_generation,bound_required,status FROM job WHERE id = ? FOR UPDATE",
                    (rs, n) -> new ResultJob(rs.getString(1), rs.getString(2), rs.getObject(3, Long.class),
                            rs.getBoolean(4), rs.getInt(5)), result.jobId());
            if (reportedJobs.size() != 1) return false;
            var job = reportedJobs.get(0);
            if (!agentId.equals(job.agentId())) return false;
            var attempts = jdbc.query(
                    "SELECT agent_id,generation,connection_id,state,auth_kind FROM job_send_attempt WHERE job_id = ? FOR UPDATE",
                    (rs, n) -> new Attempt(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5)), result.jobId());
            if (attempts.isEmpty() && job.generation() == null && List.of(0, 1, UNKNOWN).contains(job.status())) {
                // Current authentication is not historical send proof. Retain metadata only;
                // never copy the report's output/status into the job or invent an attempt.
                if (audit == null) throw new IllegalStateException("Job result audit unavailable");
                audit.logSync(null, null, "JOB_RESULT_UNVERIFIED", "job", result.jobId(),
                        sensitiveDataFilter.filter("reason=MISSING_SEND_IDENTITY, authoritative=false, reportingAgent=" + agentId
                                + ", reportingGeneration=" + generation
                                + ", reportedStatus=" + result.status() + ", reportedExitCode=" + result.exitCode()),
                        null, "unverified");
                markUnknown(result.jobId());
                return false;
            }
            if (attempts.size() != 1) return false;
            Attempt attempt = attempts.get(0);
            if (!Objects.equals(agentId, attempt.agentId()) || generation != attempt.generation()
                    || (httpAuthKind == null ? !Objects.equals(connectionId, attempt.connectionId()) : !httpAuthKind.equals(attempt.authKind()))
                    || !("SEND_STARTED".equals(attempt.state()) || "UNKNOWN".equals(attempt.state()))) return false;
            if (!Objects.equals(job.generation(), generation)
                    || (job.boundRequired() && !"BOUND".equals(attempt.authKind()))) return false;
            jdbc.update("""
                    UPDATE job_send_attempt SET state = 'RESULT', result_status = ?, result_exit_code = ?,
                        result_output = ?, result_coverage = ?, result_payload = ?, finished_at = CURRENT_TIMESTAMP(6)
                    WHERE job_id = ?
                    """, result.status(), result.exitCode(), result.output().text(), result.output().coverage(),
                    result.payload(), result.jobId());
            counters.resolveSentJob(result.jobId(), job.taskId(), result.status(), result.exitCode(),
                    result.output().text(), result.payload());
            return true;
        }));
        if (recorded && (dispatchQueue != null || shellReconciler != null)) {
            Runnable hint = () -> {
                if (dispatchQueue != null) dispatchQueue.receiptCommitted(result.jobId());
                if (shellReconciler != null) shellReconciler.receiptCommitted(result.jobId());
            };
            if (transaction == joinedReceipt) {
                connectionFence.afterCommitAndRelease(hint);
            } else {
                hint.run();
            }
        }
        return recorded;
    }

    /** Crash/afterCommit gaps become UNKNOWN records, never a resend queue. */
    @Scheduled(fixedDelay = 30000)
    public void recoverUnresolved() {
        LocalDateTime now = LocalDateTime.now();
        List<String> ids = independent.execute(tx -> jdbc.query(
                "SELECT id FROM job WHERE (status IN (0,1) AND target_generation IS NULL)"
                        + " OR (status = 0 AND created_at < ? AND NOT EXISTS"
                        + " (SELECT 1 FROM task t WHERE t.id=job.task_id AND t.source='scheduled'))"
                        + " OR (status = 1 AND (NOT EXISTS (SELECT 1 FROM job_send_attempt a WHERE a.job_id=job.id)"
                        + " OR EXISTS (SELECT 1 FROM job_send_attempt a WHERE a.job_id=job.id AND a.state='SEND_STARTED'"
                        + " AND a.lease_until < CURRENT_TIMESTAMP(6)))) ORDER BY id",
                (rs, n) -> rs.getString(1), now.minusMinutes(2)));
        // One job -> its task per transaction. Holding task A then locking another job of A
        // would invert the order against a concurrent result (job -> task).
        if (ids != null) ids.forEach(id -> recoverIfUnresolved(id, now));
    }

    private void recoverIfUnresolved(String jobId, LocalDateTime now) {
        independent.executeWithoutResult(tx -> {
            // Candidate discovery is only a hint. start() holds this same job lock while
            // inserting the attempt AND moving pending -> running in a single transaction.
            // Current locking reads after that lock cannot observe half of a send claim,
            // even if discovery happened during its commit or under a stale RR snapshot.
            var rows = jdbc.query("SELECT status,target_generation,created_at,task_id FROM job WHERE id=? FOR UPDATE",
                    (rs, n) -> new RecoveryJob(rs.getInt(1), rs.getObject(2, Long.class),
                            rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toLocalDateTime(), rs.getString(4)), jobId);
            if (rows.size() != 1) return;
            var job = rows.get(0);
            if (job.status() != 0 && job.status() != 1) return;
            if (job.status() == 0 && job.generation() != null && scheduled(job.taskId())) return;
            // JPA creates the job on the application clock, but start() leases it on the database clock.
            var attempts = jdbc.queryForList("""
                    SELECT state='SEND_STARTED' AND lease_until<CURRENT_TIMESTAMP(6)
                    FROM job_send_attempt WHERE job_id=? FOR UPDATE
                    """, Boolean.class, jobId);
            boolean missingIdentity = job.generation() == null || (job.status() == 1 && attempts.isEmpty());
            boolean abandonedPending = job.status() == 0 && job.createdAt() != null
                    && job.createdAt().isBefore(now.minusMinutes(2))
                    && (dispatchQueue == null || !dispatchQueue.ownsPending(jobId));
            boolean expiredSend = job.status() == 1 && attempts.contains(true);
            // On restart the generic recovery scan can beat the monitor sweep. An expired, never-claimed
            // monitor job is provably unsent while this row is locked, so it needs no remote receipt.
            if (monitorDispatch != null && abandonedPending && attempts.isEmpty()
                    && expireLockedMonitor(jobId, null)) return;
            if (missingIdentity || abandonedPending || expiredSend) markUnknown(jobId);
        });
    }

    private record PendingJob(int status, String taskId, Long generation) {}
    private record RecoveryJob(int status, Long generation, LocalDateTime createdAt, String taskId) {}
    private record Attempt(String agentId, long generation, String connectionId, String state, String authKind) {}
    private record ResultJob(String taskId, String agentId, Long generation, boolean boundRequired, int status) {}
    private record ResultReceipt(String jobId, int status, Integer exitCode, SafeOutput output, String payload) {}
}
