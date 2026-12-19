package com.easyshell.server.ai.tool;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.repository.TaskAccessQueryRepository;
import com.easyshell.server.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B1-a regression: AI tools used to hardcode userId to 1L, attributing every audit entry to user 1.
 * Use the actual session user and refuse execution if the context is missing.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("TaskManageTool — 用户上下文与归属校验")
class TaskManageToolTest {

    @Mock
    private TaskService taskService;
    @Mock
    private AgentRepository agentRepository;
    @Mock
    private SystemConfigRepository systemConfigRepository;
    @Mock private TaskAccessQueryRepository reads;
    @Mock private com.easyshell.server.security.LiteUserAccess users;

    private TaskManageTool tool;

    @BeforeEach
    void setUp() {
        tool = new TaskManageTool(taskService, agentRepository, systemConfigRepository, reads, users);
    }

    private Task task(String id, Long createdBy) {
        Task task = new Task();
        task.setId(id);
        task.setName("job");
        task.setCreatedBy(createdBy);
        task.setTotalCount(1);
        task.setStatus(2);
        return task;
    }

    private Optional<TaskDetailVO> detail(Task task, Job... jobs) {
        return Optional.of(new TaskDetailVO(task, List.of(jobs), null));
    }

    @Test
    @DisplayName("createTask 使用上下文中的真实 userId，而不是硬编码 1L")
    void createTask_usesRealUserIdFromContext() {
        when(agentRepository.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        Task created = task("task_new", 42L);
        when(taskService.createAndDispatch(any(TaskCreateRequest.class), eq(42L))).thenReturn(created);

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.createTask("df -h", "ag_1", "disk check", 60);

        assertThat(result).contains("task_new");
        verify(taskService).createAndDispatch(any(TaskCreateRequest.class), eq(42L));
        verify(taskService, never()).createAndDispatch(any(TaskCreateRequest.class), eq(1L));
    }

    @Test
    @DisplayName("没有用户上下文时拒绝创建任务（fail-closed，不落到臆造用户）")
    void createTask_withoutContext_isRefused() {
        String result = tool.createTask("df -h", "ag_1", "disk check", 60);

        assertThat(result).contains("拒绝");
        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("咽喉要道门禁拦下的高危脚本：转为同一确认对象，不静默成功")
    void createTask_blockedByRiskGate_convertsToConfirmation() {
        when(agentRepository.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(taskService.createAndDispatch(any(TaskCreateRequest.class), eq(42L)))
                .thenThrow(new BusinessException(449, TaskService.CONFIRMATION_REQUIRED, "Dispatch blocked pending review"));
        when(taskService.submitForConfirmation(any(TaskCreateRequest.class), eq(42L), eq("ai-chat"), eq("10.0.0.1")))
                .thenReturn(task("task_confirm", 42L));

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.createTask("rm -rf /tmp/x", "ag_1", "cleanup", 60);

        assertThat(result).contains("\"status\":\"WAITING_CONFIRMATION\"", "\"confirmationTaskId\":\"task_confirm\"", "\"executed\":false");
        verify(taskService).submitForConfirmation(any(TaskCreateRequest.class), eq(42L), eq("ai-chat"), eq("10.0.0.1"));
    }

    @Test
    @DisplayName("带聊天会话上下文时，449 使用同一 chat provenance 确认")
    void createTask_blockedInChatContext_usesChatConfirmation() {
        when(agentRepository.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(taskService.createAndDispatch(any(TaskCreateRequest.class), eq(42L)))
                .thenThrow(new BusinessException(449, TaskService.CONFIRMATION_REQUIRED, "需人工确认"));
        when(taskService.submitForConfirmation(any(TaskCreateRequest.class), eq(42L), eq("ai-chat"),
                eq("10.0.0.1"), any(), org.mockito.ArgumentMatchers.isNull())).thenReturn(task("task_chat_confirm", 42L));

        var context = new com.easyshell.server.ai.tool.scope.AiToolContext(
                42L, "10.0.0.1", "chat_1", new com.easyshell.server.ai.tool.scope.AiToolContext.Global());
        String result = tool.forContext(context).createTask("rm -rf build", "ag_1", "cleanup", 60);

        assertThat(result).contains("task_chat_confirm");
        verify(taskService).submitForConfirmation(any(TaskCreateRequest.class), eq(42L), eq("ai-chat"),
                eq("10.0.0.1"), any(), org.mockito.ArgumentMatchers.isNull());
    }

    @Test
    void bannedAndUnclassifiedRejectionsCannotCreateAConfirmation() {
        when(agentRepository.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(taskService.createAndDispatch(any(TaskCreateRequest.class), eq(42L)))
                .thenThrow(new BusinessException(449, TaskService.SCRIPT_BLOCKED, "需人工确认"))
                .thenThrow(new BusinessException(449, "Confirmation required"));
        var scoped = tool.forUser(42L, "10.0.0.1");
        scoped.createTask("df -h", "ag_1", "disk check", 60);
        scoped.createTask("df -h", "ag_1", "disk check", 60);
        verify(taskService, org.mockito.Mockito.times(2)).createAndDispatch(any(), eq(42L));
        org.mockito.Mockito.verifyNoMoreInteractions(taskService);
    }

    @Test
    void anotherActorsExecutionRemainsReadable() {
        Task foreign = task("task_foreign", 99L);
        when(reads.detail(42L, "task_foreign")).thenReturn(detail(foreign));

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.getTaskDetail("task_foreign");

        assertThat(result).contains("task_foreign");
    }

    @Test
    @DisplayName("getTaskDetail 看自己的任务正常返回详情")
    void getTaskDetail_ownTask_isReturned() {
        Task mine = task("task_mine", 42L);
        Job job = new Job();
        job.setAgentId("ag_1");
        job.setStatus(2);
        job.setExitCode(0);
        job.setOutput("ok");
        when(reads.detail(42L, "task_mine")).thenReturn(detail(mine, job));

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.getTaskDetail("task_mine");

        assertThat(result).contains("task_mine");
        assertThat(result).contains("ok");
    }

    @Test
    void listRecentTasksReadsOnePageForAnActiveLiteAccount() {
        var page = PageRequest.of(0, 20);
        var newest = IntStream.rangeClosed(1, 20).mapToObj(i -> task("task_" + i, 99L)).toList();
        when(reads.page(42L, null, 0, 20)).thenReturn(new PageImpl<>(newest, page, 250));

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.listRecentTasks();

        assertThat(result).contains("[task_1]", "[task_20]", "共 250 条").doesNotContain("[task_21]");
        assertThat(result.indexOf("[task_1]")).isLessThan(result.indexOf("[task_20]"));
        verifyNoInteractions(taskService);
        verify(reads).page(42L, null, 0, 20);
    }

    @Test
    void completedApprovalPlaceholderIsNotPolledAsAQueuedTask() {
        Task placeholder = task("approved", 42L);
        placeholder.setStatus(0);
        placeholder.setFinishedAt(java.time.LocalDateTime.now());
        when(reads.detail(42L, "approved")).thenReturn(detail(placeholder));
        var bound = tool.forUser(42L, "");
        assertThat(bound.getTaskDetail("approved")).contains("approved");
        verify(reads).detail(42L, "approved");
    }

    @Test
    void losingVisibilityDuringPollingDoesNotReleaseAnEarlierResult() {
        Task running = task("in-flight", 99L);
        running.setStatus(1);
        Job job = new Job();
        job.setOutput("early-output");
        when(reads.detail(42L, "in-flight")).thenReturn(detail(running, job)).thenReturn(Optional.empty());
        var bound = tool.forUser(42L, "");
        assertThat(bound.getTaskDetail("in-flight")).doesNotContain("early-output", "in-flight");
        verify(reads, org.mockito.Mockito.times(2)).detail(42L, "in-flight");
    }

    @Test
    void historicalJobOutputDoesNotRequireLiveHosts() {
        Task mine = task("mine", 42L);
        Job job = new Job();
        job.setAgentId("other");
        job.setOutput("secret");
        when(reads.detail(42L, "mine")).thenReturn(detail(mine, job));
        var bound = tool.forUser(42L, "");
        assertThat(bound.getTaskDetail("mine")).contains("secret");
    }

    @Test
    @DisplayName("listRecentTasks 没有上下文时拒绝查询")
    void listRecentTasks_withoutContext_isRefused() {
        String result = tool.listRecentTasks();

        assertThat(result).contains("拒绝");
        assertThat(tool.getTaskDetail("task")).contains("拒绝");
        verifyNoInteractions(taskService, reads);
    }

    @Test
    @DisplayName("目标主机不存在时不会创建任务（既有防护不回退）")
    void createTask_unknownAgent_isRejectedBeforeDispatch() {
        when(agentRepository.findActiveAgentIds(List.of("ag_missing"))).thenReturn(List.of());

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.createTask("df -h", "ag_missing", "x", 60);

        assertThat(result).contains("不存在");
        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("timeoutSeconds 非法值回退默认值（既有行为不变）")
    void createTask_invalidTimeout_fallsBackToDefault() {
        when(agentRepository.findActiveAgentIds(List.of("ag_1"))).thenReturn(List.of("ag_1"));
        when(taskService.createAndDispatch(any(TaskCreateRequest.class), anyLong()))
                .thenReturn(task("task_t", 42L));

        tool = tool.forUser(42L, "10.0.0.1");
        tool.createTask("echo hi", "ag_1", "x", 0);

        verify(taskService).createAndDispatch(
                org.mockito.ArgumentMatchers.argThat((TaskCreateRequest r) ->
                        r.getTimeoutSeconds() != null && r.getTimeoutSeconds() == 3600),
                eq(42L));
    }

    @Test
    @DisplayName("未指定目标主机时拒绝（既有防护不回退）")
    void createTask_noAgents_isRejected() {
        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.createTask("echo hi", "  ", "x", 60);

        assertThat(result).contains("未指定目标主机");
        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("查询详情时任务不存在：返回失败信息而不泄露堆栈")
    void getTaskDetail_missingTask_reportsFailure() {
        when(reads.detail(42L, "task_gone")).thenReturn(Optional.empty());

        tool = tool.forUser(42L, "10.0.0.1");
        String result = tool.getTaskDetail("task_gone");

        assertThat(result).contains("查询任务详情失败");
    }

    @Test void disabledActorCannotListOrReadHistoricalTasks() {
        var bound=tool.forUser(42L,"");
        org.mockito.Mockito.doThrow(new BusinessException(401,"Account disabled")).when(users).requireActive(42L);
        when(reads.detail(42L, "foreign")).thenReturn(Optional.empty());
        assertThat(bound.listRecentTasks()).contains("失败");
        assertThat(bound.getTaskDetail("foreign")).contains("失败");
        verifyNoInteractions(taskService);
    }

    @Test
    @DisplayName("getTaskDetail 等待执行中任务完成并重新读取最新输出，而不是返回旧快照")
    void getTaskDetail_pollsRunningTaskAndReturnsFreshCompletedOutput() {
        Task running = task("task_poll", 42L);
        running.setStatus(1);
        Task completed = task("task_poll", 42L);
        completed.setStatus(2);
        Job doneJob = new Job();
        doneJob.setAgentId("ag_1");
        doneJob.setStatus(2);
        doneJob.setExitCode(0);
        doneJob.setOutput("fresh completed output");

        when(reads.detail(42L, "task_poll")).thenReturn(detail(running)).thenReturn(detail(completed, doneJob));

        var bound = tool.forUser(42L, "10.0.0.1");
        when(reads.running(42L, "task_poll")).thenReturn(true, false);
        String result = bound.getTaskDetail("task_poll");

        assertThat(result).contains("状态: 已完成");
        assertThat(result).contains("fresh completed output");
        verify(reads, org.mockito.Mockito.times(2)).detail(42L, "task_poll");
        verify(reads, org.mockito.Mockito.times(2)).running(42L, "task_poll");
    }

    @Test
    @DisplayName("getTaskDetail 默认保留最多 200 行且按放大上限返回，不再在 50 行处截断")
    void getTaskDetail_defaultOutputLimitPreserves200Lines() {
        Task completed = task("task_lines", 42L);
        completed.setStatus(2);
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 120; i++) {
            lines.append("line-").append(i).append("\n");
        }
        Job job = new Job();
        job.setAgentId("ag_1");
        job.setStatus(2);
        job.setExitCode(0);
        job.setOutput(lines.toString());
        when(reads.detail(42L, "task_lines")).thenReturn(detail(completed, job));

        var bound = tool.forUser(42L, "10.0.0.1");
        String result = bound.getTaskDetail("task_lines");

        assertThat(result).contains("line-1");
        assertThat(result).contains("line-120");
        assertThat(result).doesNotContain("省略前");
    }

    @Test
    @DisplayName("getTaskDetail 默认等待预算随任务超时动态延长（上限 15 分钟），不再在 20 秒提前返回")
    void getTaskDetail_waitBudgetScalesWithTaskTimeoutUpToFifteenMinutes() {
        Task normal = task("task_600", 42L);
        normal.setTimeoutSeconds(600);
        Task huge = task("task_3600", 42L);
        huge.setTimeoutSeconds(3600);
        Task quick = task("task_10", 42L);
        quick.setTimeoutSeconds(10);

        assertThat(TaskDetailWait.budgetMs(normal)).isEqualTo(615_000L);
        assertThat(TaskDetailWait.budgetMs(huge)).isEqualTo(900_000L);
        assertThat(TaskDetailWait.budgetMs(quick)).isEqualTo(60_000L);
    }

    @Test void deadlineAndCancellationStopPolling() {
        TaskDetailWait.await(() -> { throw new AssertionError("polled after deadline"); }, 0, null);
        var run = new com.easyshell.server.ai.orchestrator.OrchestrationRun();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> TaskDetailWait.await(() -> {
            run.cancel();
            return true;
        }, 60_000, run)).isInstanceOf(java.util.concurrent.CancellationException.class);
    }
}
