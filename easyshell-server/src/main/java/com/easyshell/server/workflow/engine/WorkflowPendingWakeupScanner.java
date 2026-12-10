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
 * 待唤醒扫描器（§3.8 唤醒路径③ + §3.9 背压①的泵回）。
 *
 * <p>两件事：① 把 {@code queued} 的 run 在有余量时启动（全局并发上限的排队不是丢弃）；
 * ② 可选地重驱心跳过期的 running run。后者没有持久 fencing，默认关闭；本地锁不能
 * 证明跨实例或崩溃后的执行安全。</p>
 *
 * <p>注意它<b>不</b>负责审批唤醒（那在 {@code WorkflowResumeService.scanWakeups}，
 * 派生式扫 waiting 节点）——两个扫描器周期不同（10s / 10s 但关注面不同），
 * 合在一起会让"审批等待"与"排队泵回"互相阻塞。</p>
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

    /** 心跳过期的活跃 run 重新驱动（线程死亡/退避丢失的兜底） */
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

    /** 供测试：手动触发一次扫描 */
    public void scanOnce() {
        scan();
    }
}
