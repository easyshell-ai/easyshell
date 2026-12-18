package com.easyshell.server.service;

import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface TaskService {
    String SCRIPT_BLOCKED = "SCRIPT_BLOCKED";
    String CONFIRMATION_REQUIRED = "SCRIPT_CONFIRMATION_REQUIRED";


    default Task createAndDispatchSelected(TaskCreateRequest request, Long actor, DispatchSource.Selection selection) {
        throw new UnsupportedOperationException("Selected dispatch unavailable");
    }

    default Task submitForConfirmationSelected(TaskCreateRequest request, Long actor, String source, String ip,
            DispatchSource.Selection selection) {
        throw new UnsupportedOperationException("Selected confirmation unavailable");
    }

    Task createAndDispatch(TaskCreateRequest request, Long userId);

    /**
     * Resolves library scripts, substitutes parameters and assesses risk for display only.
     * The returned assessment is not a dispatch decision; {@link #createAndDispatch} still
     * enforces the single gate.
     */
    default TaskPreparation prepare(TaskCreateRequest request, Long actor) {
        throw new UnsupportedOperationException("Task preparation unavailable");
    }

    /** Trusted source is resolved again from storage; expectedScope never grants authority. */
    default Task createAndDispatch(TaskCreateRequest request, Long actor,
            com.easyshell.server.model.dto.DispatchSource source,
            com.easyshell.server.ai.resource.ResourceScope expectedScope) {
        throw new UnsupportedOperationException("Scoped dispatch unavailable");
    }

    default Task submitForConfirmation(TaskCreateRequest request, Long actor, String source, String ip,
            com.easyshell.server.model.dto.DispatchSource dispatchSource,
            com.easyshell.server.ai.resource.ResourceScope expectedScope) {
        throw new UnsupportedOperationException("Scoped confirmation unavailable");
    }

    /** Only confirmation recovery supplies frozen provenance, which evidence consumption must match. */
    default Task createAndDispatch(TaskCreateRequest request, Long actor, DispatchAuthority authority,
            String evidenceRef, com.easyshell.server.model.dto.DispatchProvenance provenance) {
        throw new UnsupportedOperationException("Frozen dispatch unavailable");
    }

    /** Persist a frozen, expiring personal confirmation; never dispatches. */
    default Task submitForConfirmation(TaskCreateRequest request, Long userId, String source, String ip) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    default Task confirmExecution(String pendingTaskId, Long userId) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    default Task confirmExecution(String pendingTaskId, Long userId,
            com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision decision) {
        throw new UnsupportedOperationException("Dispatch confirmation decision unavailable");
    }

    default void rejectExecution(String pendingTaskId, Long userId) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    /** Internal read-only mapping for scheduled reports; grants no execution authority. */
    default TaskDetailVO.Confirmation confirmationSummary(String pendingTaskId) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    /** Read-only summaries keyed by exact pending task ID. Missing evidence grants no authority. */
    Map<String, TaskDetailVO.Confirmation> confirmationSummaries(Collection<String> pendingTaskIds);

    /**
     * Dispatch entry point with explicit authority (B1-b / C-3).
     *
     * <p>Only allowlisted server callers may supply {@code authority} for their call
     * path (see {@link DispatchAuthority}); never bind it from a request body.
     * {@code evidenceRef} identifies verifiable evidence, such as an approved task
     * ID or scheduled task ID. Invalid evidence fails closed with 449. Exempted
     * dispatches are audited synchronously.</p>
     */
    Task createAndDispatch(TaskCreateRequest request, Long userId,
                           DispatchAuthority authority, String evidenceRef);

    TaskDetailVO getTaskDetail(String taskId);

    List<Task> listTasks();

    /** Ownership filter (B2): return only tasks created by the specified user. */
    List<Task> listTasks(Long createdBy);

    Page<Task> listTasks(Integer status, Pageable pageable);

    /** Paginated ownership filter (B2): return only tasks created by the specified user. */
    Page<Task> listTasksByUser(Long createdBy, Pageable pageable);

    /** Paginated ownership filter (B2): return only tasks in the specified state created by the specified user. */
    Page<Task> listTasksByUser(Integer status, Long createdBy, Pageable pageable);

    /**
     * @param agentId the agent credential subject that submitted the result; must own the job.
     */
    void reportJobResult(JobResultRequest request, String agentId);

    void appendJobLog(String jobId, String logLine, String agentId);

    /** A workflow wait deadline may stop a queued job only if it never crossed the send boundary. */
    boolean expireQueuedJob(Job job);

    void timeoutStaleJobs();

    void failRunningJobsForAgent(String agentId, String reason);
}
