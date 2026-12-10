package com.easyshell.server.service;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;

public interface TaskService {

    default Task createAndDispatchSelected(TaskCreateRequest request, Long actor,
            com.easyshell.server.model.dto.DispatchSource source,
            List<com.easyshell.server.ai.resource.ResourceScope> expectedProofs) {
        throw new UnsupportedOperationException("Selected dispatch unavailable");
    }

    default Task submitForConfirmationSelected(TaskCreateRequest request, Long actor, String source, String ip,
            com.easyshell.server.model.dto.DispatchSource dispatchSource,
            List<com.easyshell.server.ai.resource.ResourceScope> expectedProofs) {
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

    default void rejectExecution(String pendingTaskId, Long userId) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    /** Internal read-only mapping for scheduled reports; grants no execution authority. */
    default com.easyshell.server.model.vo.TaskDetailVO.Confirmation confirmationSummary(String pendingTaskId) {
        throw new UnsupportedOperationException("Dispatch confirmation unavailable");
    }

    /**
     * 带显式派发授权的咽喉要道重载（B1-b / C-3）。
     *
     * <p>{@code authority} 只能由服务端白名单调用方按调用路径传入（见
     * {@link DispatchAuthority}），绝不可从请求体绑定；{@code evidenceRef} 是该授权值
     * 的可验证证据引用（如审批通过的任务 id / 定时任务 id），证据不成立一律 449
     * （fail-closed），被豁免的派发同步写审计留痕。
     */
    Task createAndDispatch(TaskCreateRequest request, Long userId,
                           DispatchAuthority authority, String evidenceRef);

    TaskDetailVO getTaskDetail(String taskId);

    List<Task> listTasks();

    /** 归属过滤（B2）：只返回指定用户创建的任务。 */
    List<Task> listTasks(Long createdBy);

    Page<Task> listTasks(Integer status, Pageable pageable);

    /** 归属过滤（B2）：只返回指定用户创建的任务（分页）。 */
    Page<Task> listTasksByUser(Long createdBy, Pageable pageable);

    /** 归属过滤（B2）：只返回指定用户创建的指定状态任务（分页）。 */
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
