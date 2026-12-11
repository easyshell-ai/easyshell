package com.easyshell.server.service.impl;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.easyshell.server.support.TemplateH2Database;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * TaskServiceImpl regression tests for concurrent agent results and log writes.
 *
 * <p>Real H2 repositories (application-test.yml, MySQL mode) cover lost task
 * counter updates, lost or unbounded appended logs, and state persistence in
 * a post-commit dispatch failure when an agent disconnects. The tests use
 * NOT_SUPPORTED so each service call commits independently, like production
 * WebSocket handling, allowing the races to occur.</p>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@TestPropertySource(properties = {"spring.jpa.show-sql=false", "logging.level.org.hibernate.SQL=warn"})
@Import({TaskServiceImpl.class, TaskCounterService.class, TaskTargetSnapshotRepository.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("TaskServiceImpl — 并发回传结果 / 并发写日志的原子性")
class TaskServiceImplConcurrencyTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.easyshell.server.service.DispatchConfirmationService confirmations;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.easyshell.server.security.LiteUserAccess liteUsers;
    @MockitoBean private com.easyshell.server.service.JobSendLedger sendLedger;
    @MockitoBean private com.easyshell.server.service.AgentConnectionFence connectionFence;
    @MockitoBean private com.easyshell.server.security.JwtUtils jwt;
    @MockitoBean private com.easyshell.server.security.AgentCredentialGenerationValidator credentials;
    @Autowired private TaskCounterService counters;

    private static final int CONCURRENCY = 8;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private AgentRepository agentRepository;

    @MockitoBean
    private TaskLogWebSocketHandler logWebSocketHandler;

    @MockitoBean
    private AgentWebSocketHandler agentWebSocketHandler;

    @MockitoBean
    private ClusterService clusterService;

    @MockitoBean
    private TagService tagService;

    @MockitoBean
    private HostAclService hostAclService;

    @MockitoBean private com.easyshell.server.service.HostIdentityService hostIdentityService;
    @MockitoBean private com.easyshell.server.security.ScriptAccess scriptAccess;

    /**
     * Risk engine at the dispatch gate, added to TaskServiceImpl in B1-b.
     * Stub LOW for every echo hi script so these tests can focus on concurrent
     * counters, logs, and dispatch without changing their assertions.
     */
    @MockitoBean
    private CommandRiskEngine riskEngine;

    /** The gate depends on audit for exemptions. These tests use LOW scripts without authority, so audit is not invoked. */
    @MockitoBean
    private com.easyshell.server.service.AuditLogService auditLogService;

    @Autowired
    private TaskServiceImpl taskService;

    @BeforeEach
    void setUp() {
        // Generation-bound jobs and completed target snapshots are retained by DB guards.
        // Each method gets a fresh database when the previous context closes its pool.
        lenient().when(riskEngine.assessScript(anyString()))
                .thenReturn(RiskAssessment.of(RiskLevel.LOW, List.of()));
        lenient().when(hostAclService.canAccess(any(), anyString())).thenReturn(true);
        lenient().when(hostIdentityService.lock(anyString())).thenAnswer(inv ->
                new com.easyshell.server.service.HostIdentityService.Identity(inv.getArgument(0), 1L, true));
        lenient().when(hostAclService.isActiveGeneration(any(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    }

    @Test
    @DisplayName("并发回传成功结果：计数一个不丢，任务收敛到 success 终态")
    void concurrentReports_allSuccess_taskEndsSuccessWithExactCounts() throws Exception {
        Task task = newTask("concurrent-all-success", CONCURRENCY);
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) {
            jobs.add(newJob(task.getId(), "agent-" + i));
        }
        jobRepository.saveAll(jobs);

        runConcurrently(CONCURRENCY, i -> acceptedResult(
                JobResultRequest.builder()
                        .jobId(jobs.get(i).getId())
                        .status(2)
                        .exitCode(0)
                        .output("ok-" + i)
                        .build(),
                "agent-" + i));

        Task reloaded = taskRepository.findById(task.getId()).orElseThrow();
        // The original read-modify-write race could lose concurrent results, leaving successCount below eight and the task running.
        assertThat(reloaded.getSuccessCount()).isEqualTo(CONCURRENCY);
        assertThat(reloaded.getFailedCount()).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(2);
        assertThat(reloaded.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("并发回传混合结果：成功/失败/超时计数精确，任务落到 partial_success")
    void concurrentReports_mixedStatuses_taskEndsPartialSuccess() throws Exception {
        int successCount = 3;
        int failedCount = 2;
        int timeoutCount = 1;
        int total = successCount + failedCount + timeoutCount;

        Task task = newTask("concurrent-mixed", total);
        List<Job> jobs = new ArrayList<>();
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            jobs.add(newJob(task.getId(), "agent-" + i));
            statuses.add(i < successCount ? 2 : (i < successCount + failedCount ? 3 : 4));
        }
        jobRepository.saveAll(jobs);

        runConcurrently(total, i -> acceptedResult(
                JobResultRequest.builder()
                        .jobId(jobs.get(i).getId())
                        .status(statuses.get(i))
                        .exitCode(statuses.get(i) == 2 ? 0 : 1)
                        .output("out-" + i)
                        .build(),
                "agent-" + i));

        Task reloaded = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(reloaded.getSuccessCount()).isEqualTo(successCount);
        assertThat(reloaded.getFailedCount()).isEqualTo(failedCount + timeoutCount);
        assertThat(reloaded.getStatus()).isEqualTo(3);
        assertThat(reloaded.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("同一 job 被并发回传两次：只计数一次，任务仍能正确收敛")
    void concurrentDuplicateReports_sameJobCountedOnce() throws Exception {
        int total = 3;
        Task task = newTask("concurrent-duplicate-report", total);
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            jobs.add(newJob(task.getId(), "agent-" + i));
        }
        jobRepository.saveAll(jobs);

        // Four reports from four threads for three jobs: two for job 0 and one each for jobs 1 and 2.
        List<Integer> jobIndexes = List.of(0, 0, 1, 2);
        runConcurrently(jobIndexes.size(), i -> {
            int jobIndex = jobIndexes.get(i);
            acceptedResult(
                    JobResultRequest.builder()
                            .jobId(jobs.get(jobIndex).getId())
                            .status(2)
                            .exitCode(0)
                            .output("dup-" + i)
                            .build(),
                    "agent-" + jobIndex);
        });

        Task reloaded = taskRepository.findById(task.getId()).orElseThrow();
        assertThat(reloaded.getSuccessCount()).isEqualTo(total);
        assertThat(reloaded.getStatus()).isEqualTo(2);
    }

    @Test
    @DisplayName("并发写同一 job 的日志：一行都不丢，首行不带换行")
    void concurrentLogAppends_noLostLines() throws Exception {
        Task task = newTask("concurrent-log-append", 1);
        Job job = newJob(task.getId(), "agent-log");
        jobRepository.save(job);

        List<String> lines = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) {
            lines.add("log-line-" + i);
        }

        runConcurrently(CONCURRENCY, i -> taskService.appendJobLog(job.getId(), lines.get(i), "agent-log"));

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        // The old nontransactional read-modify-write could overwrite concurrent log lines, leaving only a few.
        assertThat(reloaded.getOutput()).isNotNull();
        assertThat(reloaded.getOutput().split("\n"))
                .containsExactlyInAnyOrderElementsOf(lines);
        assertThat(reloaded.getOutput()).doesNotStartWith("\n");
    }

    @Test
    @DisplayName("output 超过上限时只保留尾部，绝不写溢出的列")
    void appendJobLog_truncatesOutputToTail() {
        int maxLength = 256 * 1024;
        Task task = newTask("log-output-cap", 1);
        Job job = newJob(task.getId(), "agent-cap");
        // Seed historical output well above the limit.
        job.setOutput("h".repeat(maxLength * 2));
        jobRepository.save(job);

        taskService.appendJobLog(job.getId(), "tail-line", "agent-cap");

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getOutput()).endsWith("\ntail-line");
        assertThat(reloaded.getOutput()).hasSize(maxLength);
        assertThat(reloaded.getOutput()).startsWith("h");
    }

    @Test
    @DisplayName("终态结果之后迟到的日志不能追加，避免 bound 任务输出重复")
    void appendJobLog_afterTerminalResultIsDropped() {
        Task task = newTask("log-after-terminal", 1);
        Job job = newJob(task.getId(), "agent-terminal-log");
        job.setStatus(2);
        job.setOutput("final-result");
        jobRepository.save(job);

        taskService.appendJobLog(job.getId(), "late-duplicate-log", "agent-terminal-log");

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getOutput()).isEqualTo("final-result");
    }

    @Test
    @DisplayName("日志顺序追加：首行无换行前缀，后续按序换行拼接")
    void appendJobLog_appendsInOrderWithNewlineSeparator() {
        Task task = newTask("log-order", 1);
        Job job = newJob(task.getId(), "agent-order");
        jobRepository.save(job);

        taskService.appendJobLog(job.getId(), "first", "agent-order");
        taskService.appendJobLog(job.getId(), "second", "agent-order");

        Job reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getOutput()).isEqualTo("first\nsecond");
    }

    @Test
    @DisplayName("createAndDispatch 时 agent 全部不可达：失败 job 直接把任务推到 failed 终态")
    void createAndDispatch_allAgentsOffline_taskEndsFailed() {
        Agent offline = new Agent();
        offline.setId("agent-offline");
        offline.setHostname("offline-host");
        offline.setIp("127.0.0.1");
        offline.setStatus(0);
        agentRepository.save(offline);
        when(agentWebSocketHandler.isAgentConnected("agent-offline")).thenReturn(false);

        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("dispatch-offline");
        request.setScriptContent("echo hi");
        request.setAgentIds(List.of("agent-offline"));

        Task created = taskService.createAndDispatch(request, 1L);

        Task reloaded = taskRepository.findById(created.getId()).orElseThrow();
        // Count the failed job against the freshly inserted task row so it cannot remain running indefinitely.
        assertThat(reloaded.getFailedCount()).isEqualTo(1);
        assertThat(reloaded.getSuccessCount()).isZero();
        assertThat(reloaded.getStatus()).isEqualTo(4);
        assertThat(reloaded.getFinishedAt()).isNotNull();
    }

    @Test
    @DisplayName("派发时 agent 掉线：post-commit 在无活动事务下也要把 job/任务推到 failed 终态")
    void createAndDispatch_agentDropsAtDispatch_taskEndsFailedAfterCommit() {
        Agent online = new Agent();
        online.setId("agent-dispatch-drop");
        online.setHostname("online-host");
        online.setIp("127.0.0.1");
        online.setStatus(1);
        agentRepository.save(online);
        // The agent appears online during iteration but is disconnected when dispatch actually occurs.
        when(agentWebSocketHandler.isAgentConnected("agent-dispatch-drop")).thenReturn(true);
        when(agentWebSocketHandler.dispatchJobDetailed(any(), any(), any(), anyInt(),org.mockito.ArgumentMatchers.anyLong(),eq(false)))
                .thenReturn(AgentWebSocketHandler.DispatchResult.notSent(AgentWebSocketHandler.DispatchFailure.NOT_CONNECTED, null, null, null));

        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("dispatch-agent-drops");
        request.setScriptContent("echo hi");
        request.setAgentIds(List.of("agent-dispatch-drop"));

        // Persist state after commit without throwing even when there is no active transaction.
        Task created = taskService.createAndDispatch(request, 1L);

        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            Task reloaded = taskRepository.findById(created.getId()).orElseThrow();
            List<Job> reloadedJobs = jobRepository.findByTaskId(created.getId());
            assertThat(reloadedJobs).hasSize(1);
            assertThat(reloadedJobs.get(0).getStatus()).isEqualTo(3);
            assertThat(reloaded.getFailedCount()).isEqualTo(1);
            assertThat(reloaded.getSuccessCount()).isZero();
            assertThat(reloaded.getStatus()).isEqualTo(4);
            assertThat(reloaded.getFinishedAt()).isNotNull();
        });
    }

    @Test
    @DisplayName("派发一半掉线：掉线的 job 记 failed，任务保持 running 等其余 job 回传后收敛")
    void createAndDispatch_partialDispatchFailure_taskStaysRunningThenConverges() {
        Agent agentOk = newAgent("agent-dispatch-ok");
        Agent agentDrop = newAgent("agent-dispatch-drop2");
        agentRepository.saveAll(List.of(agentOk, agentDrop));
        when(agentWebSocketHandler.isAgentConnected(anyString())).thenReturn(true);
        when(agentWebSocketHandler.dispatchJobDetailed(eq("agent-dispatch-ok"), any(), any(), anyInt(),eq(1L),eq(false)))
                .thenReturn(AgentWebSocketHandler.DispatchResult.sent());
        // Only this agent disconnects at the moment of dispatch.
        when(agentWebSocketHandler.dispatchJobDetailed(eq("agent-dispatch-drop2"), any(), any(), anyInt(),eq(1L),eq(false)))
                .thenReturn(AgentWebSocketHandler.DispatchResult.notSent(AgentWebSocketHandler.DispatchFailure.NOT_CONNECTED, null, null, null));

        TaskCreateRequest request = new TaskCreateRequest();
        request.setName("dispatch-partial-failure");
        request.setScriptContent("echo hi");
        request.setAgentIds(List.of("agent-dispatch-ok", "agent-dispatch-drop2"));

        Task created = taskService.createAndDispatch(request, 1L);

        // After commit, the disconnected agent's job is terminal and counted once as failed; the task is still running.
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
            List<Job> jobsAfterDispatch = jobRepository.findByTaskId(created.getId());
            assertThat(jobsAfterDispatch).hasSize(2);
            Job failedJob = jobsAfterDispatch.stream()
                    .filter(j -> "agent-dispatch-drop2".equals(j.getAgentId()))
                    .findFirst().orElseThrow();
            assertThat(failedJob.getStatus()).isEqualTo(3);
            Task afterDispatch = taskRepository.findById(created.getId()).orElseThrow();
            assertThat(afterDispatch.getFailedCount()).isEqualTo(1);
            assertThat(afterDispatch.getSuccessCount()).isZero();
            assertThat(afterDispatch.getStatus()).isEqualTo(1);
            assertThat(afterDispatch.getFinishedAt()).isNull();
        });
        List<Job> jobsAfterDispatch = jobRepository.findByTaskId(created.getId());
        Job pendingJob = jobsAfterDispatch.stream()
                .filter(j -> "agent-dispatch-ok".equals(j.getAgentId()))
                .findFirst().orElseThrow();
        assertThat(pendingJob.getStatus()).isZero();

        // When the other job reports success, the task must finish with the post-commit counter update intact.
        acceptedResult(
                JobResultRequest.builder()
                        .jobId(pendingJob.getId())
                        .status(2)
                        .exitCode(0)
                        .output("ok")
                        .build(),
                "agent-dispatch-ok");

        Task reloaded = taskRepository.findById(created.getId()).orElseThrow();
        assertThat(reloaded.getSuccessCount()).isEqualTo(1);
        assertThat(reloaded.getFailedCount()).isEqualTo(1);
        assertThat(reloaded.getStatus()).isEqualTo(3);
        assertThat(reloaded.getFinishedAt()).isNotNull();
    }

    private Agent newAgent(String id) {
        Agent agent = new Agent();
        agent.setId(id);
        agent.setHostname(id + "-host");
        agent.setIp("127.0.0.1");
        agent.setStatus(1);
        return agent;
    }

    /** Counter atomicity after transport evidence admission. HTTP/WS authentication is tested
     * by JobSendLedger tests; this never mocks a successful public result writer. */
    private void acceptedResult(JobResultRequest request,String agentId) {
        var job=jobRepository.findById(request.getJobId()).orElseThrow();
        assertThat(job.getAgentId()).isEqualTo(agentId);
        job.setExitCode(request.getExitCode()); job.setOutput(request.getOutput()); job.setFinishedAt(LocalDateTime.now());
        counters.applyJobResultInNewTransaction(job,request.getStatus());
    }

    private Task newTask(String name, int totalCount) {
        Task task = new Task();
        task.setId("task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        task.setName(name);
        task.setScriptType("shell");
        task.setScriptContent("echo hi");
        task.setTimeoutSeconds(3600);
        task.setStatus(1);
        task.setTotalCount(totalCount);
        task.setSuccessCount(0);
        task.setFailedCount(0);
        task.setCreatedBy(1L);
        task.setStartedAt(LocalDateTime.now());
        return taskRepository.save(task);
    }

    private Job newJob(String taskId, String agentId) {
        Job job = new Job();
        job.setId("job_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        job.setTaskId(taskId);
        job.setAgentId(agentId);
        job.setStatus(0);
        return job;
    }

    /**
     * Start concurrent actions from one barrier. An exception in any action fails the test.
     */
    private void runConcurrently(int threads, IndexedAction action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLine = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            final int index = i;
            Callable<Void> callable = () -> {
                startLine.await();
                action.accept(index);
                return null;
            };
            futures.add(pool.submit(callable));
        }
        startLine.countDown();
        try {
            for (Future<Void> future : futures) {
                future.get();
            }
        } finally {
            pool.shutdown();
        }
    }

    @FunctionalInterface
    private interface IndexedAction {
        void accept(int index) throws Exception;
    }
}
