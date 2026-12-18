package com.easyshell.server.service.inventory;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.DispatchAuthority;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.TaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static com.easyshell.server.service.inventory.HostInventoryRepository.now;

@Service
public class HostInventoryService {
    private static final Logger log = LoggerFactory.getLogger(HostInventoryService.class);
    private static final int RUN_WINDOW_SECONDS = 120;

    private final TaskService tasks;
    private final JobRepository jobs;
    private final TaskTargetSnapshotRepository targets;
    private final LiteUserAccess users;
    private final HostInventoryRepository inventory;
    private final HostInventoryAssetService assets;
    private final TransactionTemplate consume;

    HostInventoryService(TaskService tasks, JobRepository jobs, TaskTargetSnapshotRepository targets,
                         LiteUserAccess users, HostInventoryRepository inventory, HostInventoryAssetService assets,
                         PlatformTransactionManager transactions) {
        this.tasks = tasks;
        this.jobs = jobs;
        this.targets = targets;
        this.users = users;
        this.inventory = inventory;
        this.assets = assets;
        this.consume = new TransactionTemplate(transactions);
        this.consume.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.consume.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public String collect(String agentId, long actor) {
        users.requireActive(actor);
        long generation = inventory.requireHost(agentId, actor);
        inventory.requireHost(agentId, generation, actor, true);
        var started = now();
        var request = new TaskCreateRequest();
        request.setName("Host software and system inventory");
        request.setAgentIds(List.of(agentId));
        request.setScriptContent(HostInventoryProbe.SCRIPT);
        request.setScriptType("shell");
        request.setTimeoutSeconds(HostInventoryProbe.TIMEOUT_SECONDS);
        var task = tasks.createAndDispatch(request, actor, DispatchAuthority.BUILTIN_READONLY_SCRIPT,
                HostInventoryProbe.EVIDENCE_REF);

        var snapshot = targets.findComplete(task.getId()).orElseThrow(HostInventoryService::invalidBinding);
        var taskJobs = jobs.findByTaskId(task.getId());
        if (!snapshot.targets().equals(List.of(new TaskTargetSnapshot.Target(agentId, generation))) || taskJobs.size() != 1) {
            throw invalidBinding();
        }
        var job = taskJobs.get(0);
        if (!agentId.equals(job.getAgentId()) || !Objects.equals(generation, job.getTargetGeneration())) {
            throw invalidBinding();
        }
        jobs.flush();
        inventory.bind(agentId, generation, actor, task.getId(), job.getId(), started, started.plusSeconds(RUN_WINDOW_SECONDS));
        return task.getId();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View read(String agentId, long actor, String taskId) {
        users.requireActive(actor);
        long generation = inventory.requireHost(agentId, actor);
        if (taskId != null && (taskId.isBlank() || taskId.length() > 64)) {
            throw new BusinessException(400, "Invalid inventory task ID");
        }
        var run = inventory.run(agentId, generation, taskId);
        var observed = inventory.latest(agentId, generation);
        var page = assets.pageCurrent(agentId, generation, observed, null, 100);
        var status = run == null ? (taskId == null ? null : new Run(taskId, RunStatus.UNKNOWN))
                : new Run(run.taskId(), run.status());
        return new View(agentId, generation, observed == null ? null : observed.snapshot(), status,
                page.entries(), page.previousEntries(), page.nextCursor());
    }

    @Scheduled(initialDelayString = "${easyshell.host-inventory.sweep-delay-ms:2000}",
            fixedDelayString = "${easyshell.host-inventory.sweep-delay-ms:2000}")
    public void collectReady() {
        for (var run : inventory.ready(now())) {
            try {
                // Parse only bounded, immutable receipt output before acquiring the identity lock.
                var receipt = inventory.receipt(run, true);
                var sections = prepare(run, receipt);
                consume.executeWithoutResult(transaction -> finish(run, receipt, sections));
            } catch (RuntimeException failure) {
                log.warn("Could not collect inventory task {}", run.taskId(), failure);
            }
        }
    }

    private static List<HostInventoryProbe.Section> prepare(HostInventoryRepository.RunRecord run,
                                                             HostInventoryRepository.Receipt receipt) {
        if (receipt == null || !receipt.exactProbe() || !"RESULT".equals(receipt.sendState())
                || !receipt.timely(run, now()) || !receipt.successful()) return List.of();
        try {
            var parsed = HostInventoryProbe.parse(receipt.output());
            // A complete, zero-count source is an observation. Missing or partial data is not.
            if (parsed.stream().anyMatch(section -> section.state() == HostInventoryProbe.State.FAILED
                    || section.state() == HostInventoryProbe.State.LIMITED)) return List.of();
            return parsed.stream().anyMatch(section -> section.state() == HostInventoryProbe.State.COMPLETE)
                    ? parsed : List.of();
        } catch (IllegalArgumentException invalid) {
            return List.of();
        }
    }

    private void finish(HostInventoryRepository.RunRecord run, HostInventoryRepository.Receipt prepared,
                        List<HostInventoryProbe.Section> sections) {
        if (!inventory.currentIdentity(run.agentId(), run.generation(), true)) {
            inventory.finish(run, RunStatus.FAILED, now(), null, null);
            return;
        }
        var receipt = inventory.receipt(run, false);
        if (receipt == null || !receipt.exactProbe()) {
            inventory.finish(run, RunStatus.FAILED, now(), null, null);
        } else if ("RESULT".equals(receipt.sendState()) && receipt.timely(run, now())) {
            if (prepared == null || !"RESULT".equals(prepared.sendState())
                    || !receipt.attemptId().equals(prepared.attemptId())) return;
            if (!receipt.successful() || sections.isEmpty() || losesCoverage(run, sections)) {
                inventory.finish(run, RunStatus.FAILED, receipt.received(), null, null);
            } else {
                // Latest snapshot reads order by dispatch sequence, regardless of receipt arrival order.
                inventory.finish(run, RunStatus.COMPLETED, receipt.received(), receipt.attemptId(), inventory.encode(sections));
            }
        } else if (receipt.attemptId() == null && receipt.jobFinished() != null
                && (receipt.jobStatus() == 3 || receipt.jobStatus() == 4)) {
            inventory.finish(run, RunStatus.FAILED, receipt.jobFinished(), null, null);
        } else if ("RESULT".equals(receipt.sendState()) && receipt.received() != null
                && !receipt.received().isAfter(run.deadline())) {
            inventory.finish(run, RunStatus.FAILED, now(), null, null);
        } else if (receipt.jobStatus() == JobSendLedger.UNKNOWN || !now().isBefore(run.deadline())) {
            inventory.finish(run, RunStatus.UNKNOWN, null, null, null);
        }
    }

    private boolean losesCoverage(HostInventoryRepository.RunRecord run, List<HostInventoryProbe.Section> sections) {
        // The identity lock serializes publishers. A newly unsupported source cannot clear
        // previous observations. Older completions are history only, never replacements.
        var current = inventory.latest(run.agentId(), run.generation());
        if (current == null || current.revision() >= run.id()) return false;
        for (var previous : current.snapshot().sections()) {
            if ((previous.state() == HostInventoryProbe.State.COMPLETE || !previous.items().isEmpty())
                    && sections.get(previous.source().ordinal()).state() != HostInventoryProbe.State.COMPLETE) return true;
        }
        return false;
    }

    private static IllegalStateException invalidBinding() {
        return new IllegalStateException("Inventory collection requires exactly one current task target and job");
    }

    public enum RunStatus { PENDING, COMPLETED, UNKNOWN, FAILED }
    public record Snapshot(String taskId, Instant observedAt, List<HostInventoryProbe.Section> sections) {}
    public record Run(String taskId, RunStatus status) {}
    public record View(String agentId, long generation, Snapshot snapshot, Run run,
                        List<HostInventoryAssetService.Entry> entries,
                        List<HostInventoryAssetService.PreviousEntry> previousEntries, String nextEntryCursor) {}
}
