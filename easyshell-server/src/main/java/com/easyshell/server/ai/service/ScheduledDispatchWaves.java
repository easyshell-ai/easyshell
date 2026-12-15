package com.easyshell.server.ai.service;

import com.easyshell.server.ai.service.ScheduledScriptTargets.Snapshot;
import com.easyshell.server.ai.service.ScheduledSendGuard.Binding;
import com.easyshell.server.ai.service.ScheduledSendGuard.ScheduleBusy;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskTargetSnapshot.Target;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.TaskDispatchQueue;
import com.easyshell.server.service.TaskDispatchQueue.Dispatch;
import com.easyshell.server.service.impl.TaskCounterService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** The database can stop a dispatch, but only the original committed callbacks can start one. */
@Slf4j
@Service
public class ScheduledDispatchWaves {
    public static final String SOURCE = "scheduled";
    private static final List<String> SLOTS = List.of("global:1", "global:2", "global:3", "global:4");
    private static final int WIDTH = 4;
    private static final int QUEUE_SECONDS = 30;
    private static final int HANDOFF_SECONDS = 15;
    private static final int PEER_SWEEP_SECONDS = 5;
    private static final int MAX_LOCK_DEFERRALS = 5;
    private static final long LOCK_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(180);

    private final JdbcTemplate jdbc;
    private final TaskDispatchQueue queue;
    private final TaskCounterService counters;
    private final ScheduledSendGuard guard;
    private final TransactionTemplate independent;
    private final ThreadLocal<Submission> submission = new ThreadLocal<>();
    private final ThreadLocal<Permit> sending = new ThreadLocal<>();
    private final Map<String, Plan> local = new ConcurrentHashMap<>();
    private long nextPeerSweep;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> {
                Thread thread = new Thread(r, "scheduled-script-waves");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    public ScheduledDispatchWaves(JdbcTemplate jdbc, PlatformTransactionManager transactions,
                                  TaskDispatchQueue queue, TaskCounterService counters, ObjectMapper json,
                                  ScheduledScriptTargets targets, DispatchConfirmationHmac signatures) {
        this.jdbc = jdbc;
        this.queue = queue;
        this.counters = counters;
        this.guard = new ScheduledSendGuard(jdbc, json, targets, signatures);
        independent = new TransactionTemplate(transactions);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Task submit(String occurrenceId, Snapshot snapshot, Supplier<Task> create) {
        if (submission.get() != null || !snapshot.complete() || snapshot.targets().size() > 50) throw mismatch();
        var scope = new Submission(occurrenceId, snapshot);
        // Register before the queue reservation so the plan is visible before its first handoff.
        TransactionSynchronizationManager.registerSynchronization(scope);
        submission.set(scope);
        try {
            Task task = create.get();
            if (scope.plan == null || !scope.plan.binding().task().equals(task.getId())) throw mismatch();
            return task;
        } finally {
            submission.remove();
        }
    }

    private final class Submission implements TransactionSynchronization {
        final String occurrence;
        final Snapshot snapshot;
        Plan plan;

        Submission(String occurrence, Snapshot snapshot) {
            this.occurrence = occurrence;
            this.snapshot = snapshot;
        }

        @Override public void beforeCommit(boolean readOnly) {
            // The caller binds the execution and report after create() returns, still in this transaction.
            if (plan == null || jdbc.queryForList("""
                    SELECT id FROM ai_schedule_occurrence WHERE id=? AND task_id=? AND state='SENT'
                      AND report_id IS NOT NULL AND current_wave=0 AND halted=FALSE
                    """, occurrence, plan.binding().task()).size() != 1) throw mismatch();
        }

        @Override public void afterCompletion(int status) {
            if (status == STATUS_COMMITTED && plan != null) local.put(occurrence, plan);
        }
    }

    public boolean submitting() {
        Submission scope = submission.get();
        if (scope == null) return false;
        if (!TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.getSynchronizations().contains(scope)
                || scope.plan != null) throw mismatch();
        return true;
    }

    /** Called only by TaskService after flushing the complete immutable job set. */
    public void stage(Task task, DispatchAuthority authority, String evidence, List<Target> targets,
                      List<Dispatch> jobs, TaskDispatchQueue.Reservation reservation) {
        if (!submitting() || !SOURCE.equals(task.getSource())) throw mismatch();
        Submission scope = submission.get();
        if (!scope.snapshot.targets().equals(targets) || jobs.size() != targets.size()
                || jobs.size() != task.getTotalCount()) throw mismatch();
        var binding = guard.freeze(scope.occurrence, scope.snapshot, task, authority, evidence);
        var resources = reserve(scope.occurrence, scope.snapshot);
        var waves = new HashMap<String, Integer>();
        for (int i = 0; i < jobs.size(); i++) waves.put(jobs.get(i).jobId(), wave(i));
        var plan = new Plan(binding, resources, List.copyOf(jobs), Map.copyOf(waves), new AtomicBoolean());
        jdbc.batchUpdate("""
                INSERT INTO ai_schedule_wave(job_id,occurrence_id,task_id,wave_no,released)
                VALUES(?,?,?,?,FALSE)
                """, IntStream.range(0, jobs.size()).mapToObj(i -> new Object[] {
                jobs.get(i).jobId(), scope.occurrence, task.getId(), wave(i) }).toList());
        release(plan, 0, reservation);
        scope.plan = plan;
    }

    private static BusinessException mismatch() {
        return new BusinessException(409, "SCHEDULE_DISPATCH_MISMATCH");
    }

    private Set<String> reserve(String occurrence, Snapshot snapshot) {
        var keys = new TreeSet<String>();
        snapshot.agents().forEach(id -> keys.add("host:" + id));
        if (Set.of("cluster", "tag").contains(snapshot.type())) {
            snapshot.selectors().forEach(id -> keys.add(snapshot.type() + ":" + id));
        }
        String insert = "INSERT INTO ai_schedule_reservation(resource_key,occurrence_id) VALUES(?,?)";
        for (String slot : SLOTS) {
            try {
                jdbc.update(insert, slot, occurrence);
            } catch (DuplicateKeyException occupied) {
                continue;
            }
            try {
                jdbc.batchUpdate(insert, keys.stream().map(key -> new Object[] {key, occurrence}).toList());
                keys.add(slot);
                return Set.copyOf(keys);
            } catch (DuplicateKeyException occupied) {
                throw new BusinessException(409, "SCHEDULE_TARGET_BUSY");
            }
        }
        throw new BusinessException(409, "SCHEDULE_CAPACITY_EXHAUSTED");
    }

    private record Plan(Binding binding, Set<String> resources, List<Dispatch> jobs,
                        Map<String, Integer> waves, AtomicBoolean stopped) {}

    private static final class Permit {
        final Plan plan;
        final int index;
        final int deferrals;
        long deadline;
        boolean scheduleBusy;
        boolean deferred;

        Permit(Plan plan, int index, int deferrals, long deadline) {
            this.plan = plan;
            this.index = index;
            this.deferrals = deferrals;
            this.deadline = deadline;
        }

        boolean expired() {
            return deferrals > 0 && System.nanoTime() - deadline >= 0;
        }
    }

    private static int wave(int index) { return index == 0 ? 0 : 1 + (index - 1) / WIDTH; }
    private static int first(int wave) { return wave == 0 ? 0 : 1 + (wave - 1) * WIDTH; }

    private void release(Plan plan, int wave, TaskDispatchQueue.Reservation reservation) {
        int end = Math.min(first(wave + 1), plan.jobs().size());
        int count = end - first(wave);
        if (count < 1 || jdbc.update("""
                UPDATE ai_schedule_wave SET released=TRUE,deadline=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6))
                WHERE occurrence_id=? AND task_id=? AND wave_no=? AND released=FALSE AND deadline IS NULL
                """, QUEUE_SECONDS, plan.binding().occurrence(), plan.binding().task(), wave) != count) throw mismatch();
        reservation.stage(IntStream.range(first(wave), end).mapToObj(i -> {
            Dispatch original = plan.jobs().get(i);
            var used = new AtomicBoolean();
            return new Dispatch(original.jobId(), original.timeoutSeconds(),
                    () -> used.compareAndSet(false, true) && execute(plan, i), original.expire());
        }).toList());
    }

    private boolean execute(Plan plan, int index) {
        // Serialize only entry to the socket for this execution, before acquiring any identity.
        // Otherwise siblings could reject one another on the same nonblocking parent locks.
        synchronized (plan) {
            boolean sent = false;
            long deadline = 0;
            try {
                for (int round = 0; ; round++) {
                    var permit = new Permit(plan, index, round, deadline);
                    if (plan.stopped().get() || local.get(plan.binding().occurrence()) != plan || permit.expired()) return false;
                    sending.set(permit);
                    try {
                        // Re-enter the original callback, including the ACL and connection fence.
                        sent = plan.jobs().get(index).execute().getAsBoolean();
                    } finally {
                        sending.remove();
                    }
                    if (sent || !permit.deferred) return sent;
                    deadline = permit.deadline;
                }
            } finally {
                if (!sent) plan.stopped().set(true);
            }
        }
    }

    /** Only after the socket path returned NOT_SENT / CLAIM_REJECTED and released its fence. */
    public boolean deferScheduleClaim(String job) {
        Permit permit = sending.get();
        if (permit == null || !permit.scheduleBusy || !job.equals(permit.plan.jobs().get(permit.index).jobId())
                || permit.deferrals >= MAX_LOCK_DEFERRALS || TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) return false;
        sending.remove();
        long now = System.nanoTime();
        if (permit.deferrals == 0) permit.deadline = now + LOCK_WINDOW_NANOS;
        long delay = TimeUnit.MILLISECONDS.toNanos(10L * (permit.deferrals + 1));
        if (permit.deadline - now <= delay) return false;
        try {
            TimeUnit.NANOSECONDS.sleep(delay);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (System.nanoTime() - permit.deadline >= 0) return false;
        permit.deferred = true;
        return true;
    }

    /** Invoked in JobSendLedger.start, under the connection latch and the individual Job lock. */
    public boolean allowSend(String task, String job, String agent, long generation, int timeout) {
        Permit permit = sending.get();
        if (permit == null) {
            return !jdbc.queryForList("""
                    SELECT t.id FROM task t WHERE t.id=? AND (t.source IS NULL OR t.source<>'scheduled')
                      AND NOT EXISTS (SELECT 1 FROM ai_schedule_wave w WHERE w.job_id=?)
                    """, task, job).isEmpty();
        }
        sending.remove();
        if (permit.scheduleBusy || permit.expired()) return false;
        Plan plan = permit.plan;
        Binding binding = plan.binding();
        Target target = binding.snapshot().targets().get(permit.index);
        if (plan.stopped().get() || local.get(binding.occurrence()) != plan || !task.equals(binding.task())
                || !job.equals(plan.jobs().get(permit.index).jobId()) || !target.agentId().equals(agent)
                || target.generation() != generation || timeout != binding.intent().timeoutSeconds()) return false;
        try {
            return guard.current(binding, job, wave(permit.index), plan.resources()) && !permit.expired();
        } catch (ScheduleBusy busy) {
            // Consumed: a marker for the matching callback, never another send capability.
            permit.scheduleBusy = true;
            sending.set(permit);
            return false;
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        worker.execute(() -> {
            try {
                // Only this process can advance its own work. An idle peer checks for lost
                // handoffs less often, still well inside both durable expiry windows.
                long now = System.nanoTime();
                if (local.isEmpty() && nextPeerSweep != 0 && now - nextPeerSweep < 0) return;
                nextPeerSweep = now + TimeUnit.SECONDS.toNanos(PEER_SWEEP_SECONDS);
                reconcile();
            } catch (RuntimeException failure) {
                log.warn("Scheduled dispatch reconciliation unavailable", failure);
            }
        });
    }

    @PreDestroy
    public void stop() { worker.shutdownNow(); }

    private record Active(String occurrence, String task, int wave, boolean halted, boolean unknown,
                          int total, int taskStatus) {}

    void reconcile() {
        // The four indexed slot keys are the entire frontier, including on another process.
        var prior = new HashMap<>(local);
        var active = jdbc.query("""
                SELECT o.id,o.task_id,o.current_wave,o.halted,o.state,t.total_count,t.status
                FROM ai_schedule_reservation r JOIN ai_schedule_occurrence o ON o.id=r.occurrence_id
                JOIN task t ON t.id=o.task_id
                WHERE r.resource_key IN (?,?,?,?) AND o.planned_epoch IS NOT NULL AND o.state IN ('SENT','UNKNOWN')
                """, (rs, n) -> new Active(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getBoolean(4),
                "UNKNOWN".equals(rs.getString(5)), rs.getInt(6), rs.getInt(7)), SLOTS.toArray());
        for (Active run : active) {
            prior.remove(run.occurrence());
            try {
                progress(run, local.get(run.occurrence()));
            } catch (RuntimeException failure) {
                log.warn("Cannot check scheduled dispatch {}", run.occurrence(), failure);
            }
        }
        prior.forEach(local::remove);
    }

    private record Result(String job, int wave, boolean released, boolean pending, boolean running,
                          boolean success, boolean stale) {}

    private void progress(Active run, Plan plan) {
        // Task status 7 persists until every Job is terminal. It also catches UNKNOWN -> RESULT
        // between polls while there are still held jobs, even though the ledger now says RESULT.
        if (run.halted() || run.unknown() || run.taskStatus() == 7 || plan != null && plan.stopped().get()) {
            halt(run);
            return;
        }
        var results = jdbc.query("""
                SELECT j.id,w.wave_no,w.released,
                    j.status=0 AND j.started_at IS NULL AND a.job_id IS NULL
                      AND (w.released=FALSE OR w.deadline>CURRENT_TIMESTAMP(6)),
                    j.status=1 AND a.state='SEND_STARTED' AND CURRENT_TIMESTAMP(6)<a.lease_until
                      AND CURRENT_TIMESTAMP(6)<TIMESTAMPADD(SECOND,t.timeout_seconds,a.started_at),
                    j.status=2 AND j.exit_code=0 AND a.state='RESULT' AND a.result_status=2 AND a.result_exit_code=0
                      AND a.finished_at<a.lease_until AND a.finished_at<TIMESTAMPADD(SECOND,t.timeout_seconds,a.started_at),
                    TIMESTAMPADD(SECOND,?,a.finished_at)<=CURRENT_TIMESTAMP(6)
                FROM ai_schedule_wave w JOIN job j ON j.id=w.job_id AND j.task_id=w.task_id
                JOIN task t ON t.id=j.task_id AND t.source='scheduled' AND t.status IN (1,2)
                LEFT JOIN job_send_attempt a ON a.job_id=j.id AND a.task_id=j.task_id
                  AND a.agent_id=j.agent_id AND a.generation=j.target_generation
                WHERE w.occurrence_id=? AND w.task_id=? LIMIT 51
                """, (rs, n) -> new Result(rs.getString(1), rs.getInt(2), rs.getBoolean(3),
                rs.getBoolean(4), rs.getBoolean(5), rs.getBoolean(6), rs.getBoolean(7)),
                HANDOFF_SECONDS, run.occurrence(), run.task());
        if (!valid(run, plan, results)) {
            halt(run);
            return;
        }
        if (results.stream().anyMatch(r -> r.released() && !r.success())
                || results.stream().allMatch(Result::released)) return;
        // A peer may still own the handoff. It alone can release the next wave, and only
        // briefly after the last successful receipt. A long pause loses the capability too.
        if (results.stream().allMatch(r -> !r.released() || r.stale())) {
            halt(run);
            return;
        }
        if (plan == null) return;
        try {
            Boolean advanced = independent.execute(tx -> {
                if (guard.currentReport(plan.binding(), run.wave(), plan.resources()) == null) return false;
                int next = run.wave() + 1;
                if (jdbc.update("""
                        UPDATE ai_schedule_occurrence SET current_wave=?
                        WHERE id=? AND task_id=? AND state='SENT' AND current_wave=? AND halted=FALSE
                          AND planned_epoch IS NOT NULL AND active_schedule_id=scheduled_task_id
                          AND EXISTS (SELECT 1 FROM ai_schedule_wave w JOIN job_send_attempt a ON a.job_id=w.job_id
                              WHERE w.occurrence_id=? AND w.wave_no=? AND a.state='RESULT'
                                AND TIMESTAMPADD(SECOND,?,a.finished_at)>CURRENT_TIMESTAMP(6))
                        """, next, run.occurrence(), run.task(), run.wave(),
                        run.occurrence(), run.wave(), HANDOFF_SECONDS) != 1) return false;
                int size = Math.min(WIDTH, plan.jobs().size() - first(next));
                release(plan, next, queue.reserve(size));
                return true;
            });
            if (!Boolean.TRUE.equals(advanced)) halt(run);
        } catch (ScheduleBusy busy) {
            // No wave was released. The next sweep must still meet the original receipt deadline.
            return;
        } catch (RuntimeException failure) {
            plan.stopped().set(true);
            halt(run);
            throw failure;
        }
    }

    private boolean valid(Active run, Plan plan, List<Result> results) {
        if (run.total() < 1 || run.total() > 50 || results.size() != run.total()
                || run.wave() < 0 || run.wave() > wave(run.total() - 1)) return false;
        if (plan != null && (plan.jobs().size() != run.total() || !plan.binding().task().equals(run.task()))) return false;
        int released = 0;
        for (Result r : results) {
            if (r.released() != (r.wave() <= run.wave()) || r.wave() < 0) return false;
            if (r.released()) {
                released++;
                if (!r.success() && (r.wave() != run.wave() || !r.running() && !r.pending())) return false;
            } else if (!r.pending()) return false;
            if (plan != null && plan.waves().getOrDefault(r.job(), -1) != r.wave()) return false;
        }
        return released == Math.min(run.total(), first(run.wave() + 1));
    }

    private void halt(Active run) {
        // Never hold the occurrence or a previous Job/Task lock while competing with start().
        if (!run.halted() && !Boolean.TRUE.equals(independent.execute(tx -> jdbc.update("""
                UPDATE ai_schedule_occurrence SET halted=TRUE WHERE id=? AND task_id=? AND current_wave=?
                  AND state IN ('SENT','UNKNOWN') AND planned_epoch IS NOT NULL AND halted=FALSE
                """, run.occurrence(), run.task(), run.wave()) == 1))) return;
        local.remove(run.occurrence());
        var pending = jdbc.queryForList("SELECT id FROM job WHERE task_id=? AND status=0 LIMIT 50",
                String.class, run.task());
        for (String id : pending) {
            independent.executeWithoutResult(tx -> {
                if (jdbc.queryForList("""
                        SELECT id FROM job WHERE id=? AND task_id=? AND status=0
                          AND target_generation IS NOT NULL AND started_at IS NULL
                        FOR UPDATE SKIP LOCKED
                        """, id, run.task()).isEmpty()) return;
                if (jdbc.queryForList("""
                        SELECT id FROM ai_schedule_occurrence WHERE id=? AND task_id=? AND halted=TRUE
                          AND planned_epoch IS NOT NULL AND state IN ('SENT','UNKNOWN')
                        """, run.occurrence(), run.task()).isEmpty()) return;
                Job job = new Job();
                job.setId(id);
                job.setTaskId(run.task());
                // The counter CAS also requires NOT EXISTS(job_send_attempt).
                counters.failPendingDispatch(job, 3, "Scheduled dispatch halted before send");
            });
        }
    }
}
