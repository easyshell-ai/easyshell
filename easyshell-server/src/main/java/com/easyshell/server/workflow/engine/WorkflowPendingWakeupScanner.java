package com.easyshell.server.workflow.engine;

import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Scan for runnable work (§3.8 wakeup path 3 and §3.9 backpressure path 1).
 *
 * <p>Start queued runs when capacity opens. Optionally drive active runs with
 * expired heartbeats again. That recovery is off by default: there is no durable
 * fencing, and a local lock cannot establish safety across instances or crashes.</p>
 *
 * <p>Approval wakeups are handled by {@code WorkflowResumeService.scanWakeups},
 * which scans waiting nodes separately. Both scans default to 10 seconds but have
 * different scopes; combining them would let approval and queue processing block
 * each other.</p>
 */
@Slf4j
@Component
public class WorkflowPendingWakeupScanner {
    private static final PageRequest FIRST_QUEUED = PageRequest.of(0, 1);

    private final WorkflowRunRepository runRepository;
    private final WorkflowEngine engine;
    private final WorkflowProperties properties;
    private final WorkflowRunAdmission admission;

    public WorkflowPendingWakeupScanner(WorkflowRunRepository runRepository,
                                        WorkflowEngine engine,
                                        WorkflowProperties properties,
                                        WorkflowRunAdmission admission) {
        this.runRepository = runRepository;
        this.engine = engine;
        this.properties = properties;
        this.admission = admission;
    }

    @Scheduled(fixedDelayString = "${easyshell.workflow.engine.wakeup-interval-sec:10}000",
            initialDelay = 8000)
    public void scan() {
        try {
            pumpQueued();
            if (properties.getEngine().isAutomaticRecoveryEnabled()
                    && !properties.getEngine().isDurableResumeEnabled()) {
                reDriveStaleHeartbeat();
            }
        } catch (Exception e) {
            log.error("待唤醒扫描异常: {}", e.getMessage(), e);
        }
    }

    private void pumpQueued() {
        for (int i = 0; i < admission.limit(); i++) {
            String runId = admission.serialized(this::promoteOldest);
            if (runId == null) {
                return;
            }
            // Read the promoted run only after releasing the lock and the admission connection.
            runRepository.findById(runId)
                    .filter(run -> "running".equals(run.getStatus()) && Boolean.FALSE.equals(run.getCancelRequested()))
                    .ifPresent(engine::submitDrive);
        }
    }

    private String promoteOldest() {
        if (!admission.hasCapacity()) {
            return null;
        }
        List<String> queued = runRepository.findQueuedIds(FIRST_QUEUED);
        if (queued.isEmpty()) {
            return null;
        }
        String runId = queued.get(0);
        return runRepository.startQueued(runId, LocalDateTime.now(), "scanner") == 1 ? runId : null;
    }

    /** Drive active runs with expired heartbeats again as a fallback for dead threads or lost retries. */
    private void reDriveStaleHeartbeat() {
        LocalDateTime staleBefore = LocalDateTime.now()
                .minusSeconds(properties.getEngine().getHeartbeatTimeoutSec());
        for (WorkflowRun run : runRepository.findByStatusInAndStartedAtBefore(
                List.of("running"), staleBefore)) {
            if (run.getHeartbeatAt() != null && run.getHeartbeatAt().isAfter(staleBefore)) {
                continue;
            }
            log.info("心跳过期，重新驱动: run={} heartbeatAt={}", run.getId(), run.getHeartbeatAt());
            engine.submitDrive(run);
        }
    }

    /** Trigger one scan manually in tests. */
    public void scanOnce() {
        scan();
    }
}
