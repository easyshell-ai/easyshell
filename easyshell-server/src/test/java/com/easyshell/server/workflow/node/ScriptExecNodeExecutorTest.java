package com.easyshell.server.workflow.node;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.Task;
import com.easyshell.server.model.entity.WorkflowApproval;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunProvenanceRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.ClusterService;
import com.easyshell.server.service.DispatchEvidenceVerifier;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.TagService;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.service.AgentConnectionFence;
import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.TaskLogWebSocketHandler;
import com.easyshell.server.workflow.approval.WorkflowApprovalStore;
import com.easyshell.server.workflow.engine.NodeCancelledException;
import com.easyshell.server.workflow.engine.NodeContext;
import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.engine.NodeOutcome;
import com.easyshell.server.workflow.engine.VariableStore;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.graph.DagValidator;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowEdge;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.easyshell.server.support.MigratedH2TestSupport;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.TextMessage;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Script-exec risk gate tests. Workflow scripts must pass through the single
 * {@code createAndDispatch} gate. Approval evidence that is not bound to the
 * script and targets cannot approve dispatch.
 *
 * <p>Use the real {@link CommandRiskEngine} and {@code TaskServiceImpl}. Assert
 * that unapproved HIGH and BANNED scripts fail without a task row, L1 rejects
 * unsafe substituted values before dispatch, and LOW scripts dispatch with
 * source=workflow, execToken, and an agent_versions snapshot. Also verify that
 * an unbound approval ancestor cannot authorize HIGH risk and that MEDIUM fails
 * when dispatch approval binding is unavailable.</p>
 */
@DataJpaTest(showSql = false)
@org.springframework.context.annotation.Import(com.easyshell.server.service.impl.TaskCounterService.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("script-exec 节点 — 风险门禁与派发授权（真实门禁 + 真实 TaskService）")
class ScriptExecNodeExecutorTest extends MigratedH2TestSupport {

    @Autowired
    private AgentRepository agentRepository;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private WorkflowApprovalRepository approvalRepository;
    @Autowired
    private WorkflowNodeRunRepository nodeRunRepository;
    @Autowired
    private WorkflowRunRepository runRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private jakarta.persistence.EntityManager entityManager;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private com.easyshell.server.service.impl.TaskCounterService counterService;

    @MockitoBean
    private AuditLogService auditLogService;

    private ObjectMapper objectMapper;
    private ExpressionEvaluator expressionEvaluator;
    private WorkflowApprovalStore approvalStore;
    private WorkflowProperties properties;
    private TaskService taskService;
    private ScriptExecNodeExecutor executor;
    private AgentWebSocketHandler agentHandler;
    private TaskTargetSnapshotRepository targetSnapshots;
    private HostAclService acl;
    private WorkflowRunProvenanceRepository provenanceRepository;
    private WorkflowRunProvenanceService provenanceService;
    private JobSendLedger sendLedger;
    private WebSocketSession socket;
    private final java.util.concurrent.atomic.AtomicInteger socketWrites = new java.util.concurrent.atomic.AtomicInteger();
    private final AtomicBoolean loseSendAcknowledgement = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicReference<Throwable> reporterFailure = new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.ExecutorService reporter = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopReporter() throws Exception {
        reporter.shutdown();
        assertThat(reporter.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        if (agentHandler != null) agentHandler.stopSocketWriters();
        assertThat(reporterFailure.get()).isNull();
    }

    @BeforeEach
    void setUp() throws Exception {
        // Only rejected attempts reuse a context. Discard the database after any dispatch.
        approvalRepository.deleteAllInBatch();
        nodeRunRepository.deleteAllInBatch();
        jdbc.update("DELETE FROM workflow_run_provenance WHERE task_count=0");
        runRepository.deleteAllInBatch();
        agentRepository.deleteAllInBatch();
        jdbc.update("DELETE FROM host_identity");
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?, ?, ?)", "ag-gate", 1L, 1);
        targetSnapshots = new TaskTargetSnapshotRepository(jdbc);
        provenanceRepository = org.mockito.Mockito.spy(new WorkflowRunProvenanceRepository(jdbc));

        objectMapper = new ObjectMapper();
        expressionEvaluator = new ExpressionEvaluator(objectMapper);
        approvalStore = new WorkflowApprovalStore(approvalRepository, entityManager, transactionManager);
        properties = new WorkflowProperties();
        properties.getApproval().setDispatchEnabled(false); // Isolated legacy rendering/dispatch tests; exact intent is tested end to end separately.
        properties.getEngine().setDefaultNodeTimeoutSec(300);
        properties.getEngine().setPollIntervalMs(50);

        AgenticConfigService config = mock(AgenticConfigService.class);
        lenient().when(config.getStringSet(anyString(), eq(Set.of()))).thenReturn(Set.of());
        lenient().when(config.getStringList(anyString(), eq(List.of()))).thenReturn(List.of());
        CommandRiskEngine riskEngine = new CommandRiskEngine(config);

        TaskLogWebSocketHandler logHandler = mock(TaskLogWebSocketHandler.class);
        sendLedger = new JobSendLedger(jdbc, counterService, transactionManager);
        AgentConnectionFence fence = new AgentConnectionFence(new HostIdentityService(jdbc, agentRepository), transactionManager);
        // Only the network socket is mocked. Six-argument dispatch, durable claims and
        // authenticated connection result reconciliation all execute production code.
        agentHandler = org.mockito.Mockito.spy(new AgentWebSocketHandler(null, jobRepository, jdbc));
        agentHandler.setSendProtocol(fence, sendLedger);
        acl = mock(HostAclService.class);
        provenanceService = org.mockito.Mockito.spy(new WorkflowRunProvenanceService(provenanceRepository,
                mock(WorkflowRunRepository.class), mock(WorkflowVersionRepository.class), targetSnapshots, acl, objectMapper));
        lenient().when(acl.isActiveGeneration(42L, "ag-gate", 1L)).thenReturn(true);
        taskService = new com.easyshell.server.service.impl.TaskServiceImpl(
                taskRepository, jobRepository, mock(com.easyshell.server.security.ScriptAccess.class), agentRepository,
                counterService, logHandler, agentHandler, mock(ClusterService.class),
                mock(TagService.class), riskEngine, auditLogService,
                List.of(new com.easyshell.server.workflow.gate.WorkflowApprovalEvidenceVerifier(
                        approvalRepository), mock(DispatchEvidenceVerifier.class)), acl,
                new HostIdentityService(jdbc, agentRepository), targetSnapshots);
        com.easyshell.server.workflow.WorkflowTestUsers.active(taskService);
        org.springframework.test.util.ReflectionTestUtils.setField(taskService, "sendLedger", sendLedger);
        org.springframework.test.util.ReflectionTestUtils.setField(agentHandler, "taskService", taskService);

        executor = new ScriptExecNodeExecutor(taskService, mock(ClusterService.class),
                mock(TagService.class), agentRepository, jobRepository, taskRepository,
                approvalRepository, nodeRunRepository, runRepository, entityManager, approvalStore, expressionEvaluator, riskEngine,
                new DagValidator(expressionEvaluator), new SensitiveDataFilter(), objectMapper,
                properties, transactionManager);
        executor.setProvenanceDependencies(provenanceService, provenanceRepository, targetSnapshots);

        Agent agent = new Agent();
        agent.setId("ag-gate");
        agent.setHostname("gate-host");
        agent.setIp("127.0.0.1");
        agent.setStatus(1);
        agentRepository.save(agent);
        var springSocket = mock(org.springframework.web.socket.adapter.standard.StandardWebSocketSession.class);
        var tomcatSocket = mock(org.apache.tomcat.websocket.WsSession.class);
        Map<String, Object> transportProperties = new java.util.HashMap<>();
        org.mockito.Mockito.when(tomcatSocket.getUserProperties()).thenReturn(transportProperties);
        org.mockito.Mockito.when(springSocket.getNativeSession()).thenReturn(tomcatSocket);
        socket = springSocket;
        java.time.Instant expiry = java.time.Instant.now().plusSeconds(3600);
        Map<String, Object> attributes = new java.util.HashMap<>();
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_ID, "ag-gate");
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, 1L);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, expiry);
        attributes.put(WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND, WebSocketAuthInterceptor.AgentAuthKind.BOUND);
        attributes.put(WebSocketAuthInterceptor.ATTR_BOUND_AGENT,
                new WebSocketAuthInterceptor.BoundAgent("ag-gate", 1L, expiry));
        org.mockito.Mockito.when(socket.getAttributes()).thenReturn(attributes);
        org.mockito.Mockito.when(socket.isOpen()).thenReturn(true);
        org.mockito.Mockito.when(socket.getId()).thenReturn("script-exec-test-socket");
        org.mockito.Mockito.doAnswer(invocation -> {
            TextMessage message = invocation.getArgument(0);
            String jobId = objectMapper.readTree(message.getPayload()).get("jobId").asText();
            // Observe the committed irreversible claim from a separate transaction before replying.
            assertThat(sendLedger.hasAttempt(jobId)).isTrue();
            assertThat(jdbc.queryForObject("SELECT auth_kind FROM job_send_attempt WHERE job_id = ?", String.class, jobId)).isEqualTo("BOUND");
            assertThat(jdbc.queryForObject("SELECT generation FROM job_send_attempt WHERE job_id = ?", Long.class, jobId)).isEqualTo(1L);
            socketWrites.incrementAndGet();
            if (loseSendAcknowledgement.get()) throw new java.io.IOException("simulated ambiguous socket write");
            reporter.submit(() -> {
                try {
                    agentHandler.handleMessage(socket, new TextMessage(objectMapper.writeValueAsString(Map.of(
                            "type", "result", "jobId", jobId, "status", 2, "exitCode", 0, "output", "ok"))));
                    assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id = ?", String.class, jobId)).isEqualTo("RESULT");
                } catch (Throwable failure) { reporterFailure.set(failure); }
            });
            return null;
        }).when(socket).sendMessage(any());
        agentHandler.afterConnectionEstablished(socket);
        assertThat(transportProperties)
                .containsEntry("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 4000L)
                .containsEntry("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT", 1000L)
                .containsEntry("org.apache.tomcat.websocket.ABNORMAL_SESSION_CLOSE_SEND_TIMEOUT", 100L);
        assertThat(agentHandler.isAgentConnected("ag-gate")).isTrue();
    }

    private WorkflowNode node(String script, Map<String, Object> extraConfig) {
        WorkflowNode node = new WorkflowNode();
        node.setKey("clean");
        node.setType("script-exec");
        node.setName("clean");
        Map<String, Object> config = new java.util.LinkedHashMap<>();
        config.put("script", script);
        config.put("targets", Map.of("mode", "explicit", "agentIds", List.of("ag-gate")));
        config.put("timeoutSeconds", 60);
        if (extraConfig != null) {
            config.putAll(extraConfig);
        }
        node.setConfig(config);
        return node;
    }

    private WorkflowRun newRun() {
        WorkflowRun run = new WorkflowRun();
        run.setId("wfr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        run.setWorkflowId(1L);
        run.setVersionId(1L);
        run.setVersionNo(1);
        run.setStatus("running");
        run.setStartedBy(42L);
        run.setStartedAt(LocalDateTime.now());
        runRepository.saveAndFlush(run);
        jdbc.update("INSERT INTO workflow_run_provenance VALUES (?, ?, ?, 'HOST', 0, 1)",
                run.getId(), 1L, "a".repeat(64));
        return run;
    }

    @Test void explicitTaskTimeoutMustBePositiveIntegralAndDefaultRemainsDiagnosticOnly() {
        for (Object invalid : List.of(0, -1, 1.5, "bad", "60")) {
            var candidate = node("echo ready", Map.of("timeoutSeconds", invalid));
            var sink = new com.easyshell.server.workflow.graph.ValidationIssue.Sink();
            executor.validate(candidate, new com.easyshell.server.workflow.model.WorkflowDefinition(), sink);
            assertThat(sink.issues()).anyMatch(issue -> "SCRIPT_TIMEOUT_INVALID".equals(issue.code()));
        }
        var candidate = node("echo ready", Map.of()); candidate.getConfig().remove("timeoutSeconds");
        var sink = new com.easyshell.server.workflow.graph.ValidationIssue.Sink();
        executor.validate(candidate, new com.easyshell.server.workflow.model.WorkflowDefinition(), sink);
        assertThat(sink.hasError()).isFalse();
        assertThat(sink.issues()).anyMatch(issue -> "SCRIPT_TIMEOUT_EXCEEDS_NODE".equals(issue.code()));
        assertThat(candidate.configInt("timeoutSeconds", 3600)).isEqualTo(3600);
    }

    private WorkflowNodeRun newNodeRun(WorkflowRun run, String id) {
        WorkflowNodeRun nodeRun = new WorkflowNodeRun();
        nodeRun.setId(id);
        nodeRun.setRunId(run.getId());
        nodeRun.setNodeKey("clean");
        nodeRun.setNodeType("script-exec");
        nodeRun.setAttempt(1);
        nodeRun.setStatus("running");
        return nodeRunRepository.saveAndFlush(nodeRun);
    }

    private NodeContext context(WorkflowRun run, WorkflowNodeRun nodeRun, WorkflowNode node,
                                VariableStore variables) {
        return context(run, nodeRun, node, variables, new AtomicBoolean());
    }

    @Test
    void committedCancellationPreventsNewTask() {
        WorkflowRun run = newRun();
        WorkflowNodeRun attempt = newNodeRun(run, "wnr-cancel-first");
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                assertThat(runRepository.requestCancelAtomically(run.getId())).isEqualTo(1));
        assertThatThrownBy(() -> executor.execute(context(run, attempt, node("df -h", null), new VariableStore())))
                .isInstanceOf(NodeCancelledException.class);
        assertThat(taskRepository.count()).isZero();
        assertThat(jobRepository.count()).isZero();
        assertThat(nodeRunRepository.findById(attempt.getId()).orElseThrow().getTaskId()).isNull();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    void cancellationHoldingRunLockBlocksDispatchAndWins() throws Exception {
        WorkflowRun run = newRun();
        WorkflowNodeRun attempt = newNodeRun(run, "wnr-cancel-race");
        NodeContext ctx = context(run, attempt, node("df -h", null), new VariableStore());
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempting = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var cancel = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                runRepository.lockById(run.getId()).orElseThrow();
                assertThat(runRepository.requestCancelAtomically(run.getId())).isEqualTo(1);
                locked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            var dispatch = pool.submit(() -> {
                attempting.countDown();
                return executor.execute(ctx);
            });
            assertThat(attempting.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> dispatch.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            cancel.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> dispatch.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(NodeCancelledException.class);
            assertThat(taskRepository.count()).isZero();
            assertThat(jobRepository.count()).isZero();
            assertThat(nodeRunRepository.findById(attempt.getId()).orElseThrow().getTaskId()).isNull();
            verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void legacyAiScriptRequiresHumanDominatingApprovalAndNoRaw() {
        WorkflowRun run = newRun();
        WorkflowNode ai = new WorkflowNode();
        ai.setKey("ai");
        ai.setType("classifier");
        WorkflowNode gate = new WorkflowNode();
        gate.setKey("gate");
        gate.setType("approval");
        WorkflowNode script = node("echo {{X:raw}}", Map.of("rawParams", List.of("X"),
                "parameters", Map.of("X", "constant")));
        WorkflowEdge first = new WorkflowEdge();
        first.setFrom("ai"); first.setTo("gate");
        WorkflowEdge second = new WorkflowEdge();
        second.setFrom("gate"); second.setTo("clean");
        WorkflowDefinition def = new WorkflowDefinition();
        def.setNodes(List.of(ai, gate, script));
        def.setEdges(List.of(first, second));
        VariableStore vars = new VariableStore();
        NodeContext ctx = new NodeContext(run, newNodeRun(run, "wnr-ai"), script, def, vars,
                Executors.newFixedThreadPool(2), new AtomicBoolean(), new AtomicBoolean(), false, e -> {}, vars);
        assertThatThrownBy(() -> executor.execute(ctx)).isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("AI_OUTPUT_RAW_FORBIDDEN"));
        script.setConfig(Map.of("script", "df -h", "targets", Map.of("mode", "explicit", "agentIds", List.of("ag-gate"))));
        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId(run.getId()); approval.setNodeKey("gate"); approval.setNodeType("approval");
        approval.setTitle("确认"); approval.setStatus("approved");
        approval.setExpiresAt(LocalDateTime.now().plusHours(1));
        approval = approvalRepository.saveAndFlush(approval);
        assertThatThrownBy(() -> executor.execute(ctx)).isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("AI_APPROVAL_REQUIRED"));
        approval.setDecidedBy(9L);
        approvalRepository.saveAndFlush(approval);
        WorkflowEdge bypass = new WorkflowEdge();
        bypass.setFrom("ai"); bypass.setTo("clean");
        def.setEdges(List.of(first, second, bypass));
        assertThatThrownBy(() -> executor.execute(ctx)).isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("AI_APPROVAL_REQUIRED"));
        assertThat(taskRepository.count()).isZero();
    }

    private NodeContext context(WorkflowRun run, WorkflowNodeRun nodeRun, WorkflowNode node,
                                VariableStore variables, AtomicBoolean cancelled) {
        WorkflowDefinition def = new WorkflowDefinition();
        def.setNodes(List.of(node));
        return new NodeContext(run, nodeRun, node, def, variables, Executors.newFixedThreadPool(2),
                cancelled, new AtomicBoolean(), false, event -> {
        }, variables);
    }

    @ParameterizedTest
    @ValueSource(strings = {"find /var/log -name '*.log' -delete", "systemctl restart nginx", "rm -rf /"})
    void defaultPolicyBlocksMediumHighAndBannedScriptsBeforeDispatch(String script) {
        WorkflowRun run = newRun();
        assertThatThrownBy(() -> executor.execute(context(run, newNodeRun(run, "wnr-gate-1"),
                node(script, null), new VariableStore())))
                .isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("RISK_BLOCKED"));
        assertThat(taskRepository.count()).isZero();
        assertThat(jobRepository.count()).isZero();
        assertThat(socketWrites.get()).isZero();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    @DisplayName("参数值注入在 L1 即被拒：$(reboot) 走不到派发，也没有 task 行")
    void parameterInjectionRejectedBeforeDispatch() {
        WorkflowRun run = newRun();
        assertThatThrownBy(() -> executor.execute(context(run, newNodeRun(run, "wnr-gate-3"),
                node("echo {{MSG}}", Map.of("parameters", Map.of("MSG", "$(reboot)"))),
                new VariableStore())))
                .isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("PARAM_UNSAFE"));
        assertThat(taskRepository.count()).isZero();
    }

    @Test
    @DirtiesContext
    @DisplayName("LOW 脚本正常派发：落 task/job 行，execToken + agent_versions + source=workflow")
    void lowRiskScriptIsDispatched() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-gate-4");
        VariableStore variables = new VariableStore();

        NodeOutcome outcome = executor.execute(context(run, nodeRun,
                node("df -h", Map.of("outputVar", "disk")), variables));

        assertThat(outcome).isEqualTo(NodeOutcome.SUCCEEDED);
        assertThat(nodeRun.getTaskId()).startsWith("task_");
        assertThat(nodeRun.getInputJson()).contains("\"parameters\"");
        assertThat(nodeRun.getAgentVersions()).contains("ag-gate");
        Task task = taskRepository.findById(nodeRun.getTaskId()).orElseThrow();
        assertThat(task.getSource()).isEqualTo("workflow");
        assertThat(task.getName()).contains(run.getId() + ":clean:1");   // execToken, the third idempotency mechanism
        assertThat(jobRepository.findByTaskId(task.getId())).hasSize(1);
        assertThat(targetSnapshots.findComplete(task.getId()).orElseThrow().targets())
                .containsExactly(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target("ag-gate", 1L));
        assertThat(variables.resolve("nodes.clean.output")).isPresent();
        assertThat(nodeRunRepository.findById(nodeRun.getId()).orElseThrow().getTaskId()).isEqualTo(task.getId());
        assertThat(provenanceRepository.findComplete(run.getId()).orElseThrow().taskIds()).containsExactly(task.getId());
        assertThat(socketWrites.get()).isEqualTo(1);
        assertThat(task.getSuccessCount()).isEqualTo(1);
        assertThat(jobRepository.findByTaskId(task.getId()).get(0).getStatus()).isEqualTo(2);
        verify(agentHandler).dispatchJobDetailed(eq("ag-gate"), any(), eq("df -h"), eq(60), eq(1L), eq(false));
    }

    @Test
    void associationFailureRollsBackTaskSnapshotBindingAndDispatch() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-provenance-failure");
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("injected association failure");
        }).when(provenanceService).associateTask(eq(run.getId()), anyString());

        assertThatThrownBy(() -> executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore())))
                .isInstanceOf(IllegalStateException.class).hasMessage("injected association failure");
        assertThat(taskRepository.count()).isZero();
        assertThat(jobRepository.count()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task_target_snapshot", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task_target_snapshot_item", Integer.class)).isZero();
        assertThat(nodeRunRepository.findById(nodeRun.getId()).orElseThrow().getTaskId()).isNull();
        assertThat(provenanceRepository.findComplete(run.getId()).orElseThrow().taskIds()).isEmpty();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    @DirtiesContext
    void recoveryRejectsMissingHistoricalProvenanceWithoutBackfill() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-missing-provenance");
        executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore()));
        // Model unavailable historical evidence at the read boundary; never delete protected rows.
        org.mockito.Mockito.doReturn(java.util.Optional.empty()).when(provenanceRepository).findComplete(run.getId());
        assertThatThrownBy(() -> executor.execute(context(run, newNodeRunReference(run, nodeRun.getId()),
                node("df -h", null), new VariableStore()))).isInstanceOf(IllegalStateException.class);
        verify(provenanceRepository, never()).create(eq(run.getId()), anyLong(), anyString(), anyString());
        assertThat(taskRepository.count()).isEqualTo(1);
        assertThat(jobRepository.count()).isEqualTo(1);
        assertThat(socketWrites.get()).isEqualTo(1);
    }

    @Test
    @DirtiesContext
    void recoveryRejectsNonHostBoundTaskProvenanceWithoutRedispatch() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-wrong-provenance-kind");
        executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore()));
        org.mockito.Mockito.doReturn(java.util.Optional.of(
                        new WorkflowRunProvenanceRepository.Provenance(1L, "a".repeat(64), "PURE", List.of())))
                .when(provenanceRepository).findComplete(run.getId());

        assertThatThrownBy(() -> executor.execute(context(run, newNodeRunReference(run, nodeRun.getId()),
                node("df -h", null), new VariableStore())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Invalid bound task provenance");
        assertThat(taskRepository.count()).isEqualTo(1);
        assertThat(jobRepository.count()).isEqualTo(1);
        assertThat(socketWrites.get()).isEqualTo(1);
    }

    @Test
    @DirtiesContext
    void terminalAttemptIsNeitherReusedNorRedispatched() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-terminal-attempt");
        executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore()));
        nodeRun.setStatus("succeeded");
        nodeRunRepository.saveAndFlush(nodeRun);

        assertThatThrownBy(() -> executor.execute(context(run, newNodeRunReference(run, nodeRun.getId()),
                node("df -h", null), new VariableStore())))
                .isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode())
                        .isEqualTo("ATTEMPT_NOT_RUNNING"));
        assertThat(taskRepository.count()).isEqualTo(1);
        assertThat(jobRepository.count()).isEqualTo(1);
        assertThat(socketWrites.get()).isEqualTo(1);
    }

    @Test
    void lowRiskScriptCannotDispatchWithoutHostExecuteGrant() {
        org.mockito.Mockito.when(acl.isActiveGeneration(42L, "ag-gate", 1L)).thenReturn(false);
        WorkflowRun run = newRun();
        assertThatThrownBy(() -> executor.execute(context(run, newNodeRun(run, "wnr-no-grant"),
                node("df -h", null), new VariableStore())))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        assertThat(taskRepository.count()).isZero();
        assertThat(jobRepository.count()).isZero();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    @DirtiesContext
    void recoveryReusesBoundTaskBeforeValidatingChangedConfiguration() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-recovery");
        executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore()));
        String taskId = nodeRun.getTaskId();
        long approvals = approvalRepository.count();
        WorkflowNodeRun stale = newNodeRunReference(run, nodeRun.getId());
        assertThat(executor.execute(context(run, stale, node("", null), new VariableStore())))
                .isEqualTo(NodeOutcome.SUCCEEDED);
        assertThat(stale.getTaskId()).isEqualTo(taskId);
        assertThat(taskRepository.count()).isEqualTo(1);
        assertThat(approvalRepository.count()).isEqualTo(approvals);
        assertThat(socketWrites.get()).isEqualTo(1);
    }

    @Test
    @DirtiesContext
    void concurrentExecutionsBindOnlyOneTask() throws Exception {
        WorkflowRun run = newRun();
        WorkflowNodeRun original = newNodeRun(run, "wnr-concurrent");
        var pool = Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var one = pool.submit(() -> {
                start.await();
                return executor.execute(context(run, original, node("df -h", null), new VariableStore()));
            });
            var two = pool.submit(() -> {
                start.await();
                return executor.execute(context(run, newNodeRunReference(run, original.getId()),
                        node("df -h", null), new VariableStore()));
            });
            start.countDown();
            assertThat(one.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(NodeOutcome.SUCCEEDED);
            assertThat(two.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(NodeOutcome.SUCCEEDED);
            assertThat(taskRepository.count()).isEqualTo(1);
            assertThat(jobRepository.count()).isEqualTo(1);
            assertThat(socketWrites.get()).isEqualTo(1);
            assertThat(nodeRunRepository.findById(original.getId()).orElseThrow().getTaskId()).isNotNull();
        } finally {
            pool.shutdownNow();
        }
    }

    private WorkflowNodeRun newNodeRunReference(WorkflowRun run, String id) {
        WorkflowNodeRun row = new WorkflowNodeRun();
        row.setId(id);
        row.setRunId(run.getId());
        row.setNodeKey("clean");
        row.setAttempt(1);
        return row;
    }

    @Test
    @DirtiesContext
    void unknownSendExpiresQueuedSiblingButRecoveryNeverRedispatches() {
        loseSendAcknowledgement.set(true);
        WorkflowRun run = newRun();
        WorkflowNodeRun attempt = newNodeRun(run, "wnr-unknown");
        assertThatThrownBy(() -> executor.execute(context(run, attempt, node("df -h", null), new VariableStore())))
                .isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("TASK_OUTCOME_UNKNOWN"));
        String taskId = nodeRunRepository.findById(attempt.getId()).orElseThrow().getTaskId();
        Job unknown = jobRepository.findByTaskId(taskId).get(0);
        assertThat(taskRepository.findById(taskId).orElseThrow().getFailedCount()).isZero();
        // Seed an unclaimed sibling after the send loss so no dispatch worker can claim it during the test.
        Job queued = new Job();
        queued.setId("job-unclaimed-workflow");
        queued.setTaskId(taskId);
        queued.setAgentId(unknown.getAgentId());
        queued.setTargetGeneration(unknown.getTargetGeneration());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.update("UPDATE task SET total_count=2 WHERE id=?", taskId);
            jobRepository.saveAndFlush(queued);
        });

        for (int reentry = 0; reentry < 2; reentry++) {
            assertThatThrownBy(() -> executor.execute(context(run, newNodeRunReference(run, attempt.getId()),
                    node("df -h", null), new VariableStore())))
                    .isInstanceOf(NodeFailedException.class)
                    .satisfies(e -> assertThat(((NodeFailedException) e).getCode()).isEqualTo("TASK_OUTCOME_UNKNOWN"));
            assertThat(jobRepository.findById(queued.getId()).orElseThrow().getStatus()).isEqualTo(4);
            assertThat(taskRepository.findById(taskId).orElseThrow().getFailedCount()).isEqualTo(1);
        }
        assertThat(taskRepository.count()).isEqualTo(1);
        assertThat(jobRepository.count()).isEqualTo(2);
        assertThat(socketWrites.get()).isEqualTo(1);
        Task task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getSuccessCount()).isZero();
        assertThat(jobRepository.findById(unknown.getId()).orElseThrow().getStatus()).isEqualTo(JobSendLedger.UNKNOWN);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE state = 'UNKNOWN'", Integer.class)).isEqualTo(1);
        verify(agentHandler).dispatchJobDetailed(eq("ag-gate"), any(), eq("df -h"), eq(60), eq(1L), eq(false));
    }

    @Test
    @DirtiesContext
    void sourceUpdateDoesNotOverwriteOfflineTaskTerminalCounters() {
        Agent agent = agentRepository.findById("ag-gate").orElseThrow();
        agent.setStatus(0);
        agentRepository.saveAndFlush(agent);
        org.mockito.Mockito.when(socket.isOpen()).thenReturn(false);
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-offline");
        assertThatThrownBy(() -> executor.execute(context(run, nodeRun, node("df -h", null), new VariableStore())))
                .isInstanceOf(NodeFailedException.class);
        Task task = taskRepository.findById(nodeRun.getTaskId()).orElseThrow();
        assertThat(task.getSource()).isEqualTo("workflow");
        assertThat(task.getFailedCount()).isEqualTo(1);
        assertThat(task.getStatus()).isNotEqualTo(1);
    }

    @Test
    void conflictMarkerDoesNotOverwriteTerminalAttempt() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-terminal");
        nodeRun.setStatus("succeeded");
        nodeRunRepository.saveAndFlush(nodeRun);
        Integer updated = new TransactionTemplate(transactionManager).execute(tx ->
                nodeRunRepository.markFailedIfPresent(run.getId(), "clean", 1, "conflict", LocalDateTime.now()));
        assertThat(updated).isZero();
        assertThat(nodeRunRepository.findById(nodeRun.getId()).orElseThrow().getStatus()).isEqualTo("succeeded");
    }

    @Test
    @DisplayName("临时安全限制：未绑定脚本和目标的祖先审批不能授权 HIGH 脚本，门禁返回 449")
    void approvedAncestorWithoutDispatchBindingRejectsHighRiskScript() {
        WorkflowRun run = newRun();
        WorkflowApproval approval = new WorkflowApproval();
        approval.setRunId(run.getId());
        approval.setNodeKey("gate");
        approval.setNodeType("approval");
        approval.setTitle("确认");
        approval.setStatus("approved");
        approval.setDecidedBy(9L);
        approval.setDecidedAt(LocalDateTime.now());
        approval.setExpiresAt(LocalDateTime.now().plusHours(1));
        approvalRepository.saveAndFlush(approval);

        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-gate-5");
        WorkflowNode clean = node("systemctl restart nginx", null);
        WorkflowNode gate = new WorkflowNode();
        gate.setKey("gate");
        gate.setType("approval");
        gate.setConfig(new java.util.LinkedHashMap<>(Map.of("title", "确认")));
        WorkflowEdge edge = new WorkflowEdge();
        edge.setId("e1");
        edge.setFrom("gate");
        edge.setTo("clean");
        WorkflowDefinition def = new WorkflowDefinition();
        def.setNodes(List.of(gate, clean));
        def.setEdges(List.of(edge));

        NodeContext ctx = new NodeContext(run, nodeRun, clean, def, new VariableStore(),
                Executors.newFixedThreadPool(2), new AtomicBoolean(), new AtomicBoolean(), false,
                event -> {
                }, new VariableStore());

        assertThatThrownBy(() -> executor.execute(ctx))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(449));
        assertThat(nodeRun.getTaskId()).isNull();
        assertThat(taskRepository.count()).isZero();
        assertThat(jobRepository.count()).isZero();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    @DisplayName("MEDIUM 脚本 + allow_medium：派发审批绑定不可用时失败，不创建审批")
    void mediumScriptFailsWithoutDispatchApprovalBinding() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-gate-6");
        long existingApprovals = approvalRepository.count();

        assertThatThrownBy(() -> executor.execute(context(run, nodeRun,
                node("find /var/log -name '*.log' -delete", Map.of("riskPolicy", "allow_medium")),
                new VariableStore())))
                .isInstanceOf(NodeFailedException.class)
                .satisfies(e -> assertThat(((NodeFailedException) e).getCode())
                        .isEqualTo("WORKFLOW_DISPATCH_APPROVAL_UNAVAILABLE"));

        assertThat(nodeRun.getApprovalId()).isNull();
        assertThat(approvalRepository.count()).isEqualTo(existingApprovals);
        assertThat(taskRepository.count()).isZero();
        verify(agentHandler, never()).dispatchJobDetailed(any(), any(), any(), anyInt(), anyLong(), anyBoolean());
    }

    @Test
    @DirtiesContext
    void variableDiscoveryAndVersionEvidenceUseSeparateOrderedBatches() {
        WorkflowRun run = newRun();
        WorkflowNodeRun attempt = newNodeRun(run, "wnr-variable-evidence");
        jdbc.update("UPDATE agent SET agent_version='before' WHERE id='ag-gate'");
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('ag-alpha','alpha','192.0.2.1',0)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('ag-alpha',2,1)");
        org.mockito.Mockito.when(acl.isActiveGeneration(42L, "ag-alpha", 2L)).thenReturn(true);
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.callRealMethod();
            jdbc.update("UPDATE agent SET agent_version='bound' WHERE id='ag-gate'");
            return null;
        }).when(provenanceService).associateTask(eq(run.getId()), anyString());
        VariableStore variables = new VariableStore();
        variables.putInput("hosts", List.of("ag-gate", "ag-alpha", "ag-gate"));
        WorkflowNode script = node("df -h", Map.of("targets", Map.of("mode", "variable", "variableRef", "run.input.hosts")));

        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            assertThat(executor.execute(context(run, attempt, script, variables))).isEqualTo(NodeOutcome.SUCCEEDED);
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '% from agent % in (%'
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, Long.class)).isEqualTo(2L);
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        assertThat(attempt.getAgentVersions()).isEqualTo("{\"ag-gate\":\"bound\",\"ag-alpha\":\"null\"}");
        var ordered = org.mockito.Mockito.inOrder(acl);
        ordered.verify(acl).isActiveGeneration(42L, "ag-alpha", 2L);
        ordered.verify(acl, org.mockito.Mockito.atLeastOnce()).isActiveGeneration(42L, "ag-gate", 1L);
        assertThat(jobRepository.findByTaskId(attempt.getTaskId())).hasSize(2);
        assertThat(socketWrites.get()).isOne();
    }

    @Test
    @DisplayName("targets.mode=variable 引用不存在的 agent：执行前校验失败（host-list 规则）")
    void variableTargetsValidatedBeforeExecution() {
        WorkflowRun run = newRun();
        VariableStore variables = new VariableStore();
        var hosts = new java.util.ArrayList<String>();
        for (int i = 0; i < 500; i++) hosts.add("agent-" + i);
        jdbc.batchUpdate("INSERT INTO agent(id,hostname,ip,status) VALUES(?,?,'192.0.2.2',0)",
                hosts.stream().map(id -> new Object[]{id, id}).toList());
        hosts.addAll(List.of("agent-0", "z-missing", "a-missing"));
        variables.putNodeOutput("disk", "disk", Map.of("hostList", hosts));
        var ctx = context(run, newNodeRun(run, "wnr-gate-8"), node("df -h", Map.of("targets", Map.of(
                "mode", "variable", "variableRef", "nodes['disk'].output.hostList"))), variables);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            assertThatThrownBy(() -> executor.execute(ctx)).isInstanceOfSatisfying(NodeFailedException.class, failure -> {
                assertThat(failure.getCode()).isEqualTo("WORKFLOW_TYPE_MISMATCH");
                assertThat(failure.getMessage()).endsWith("z-missing");
            });
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '% from agent %'
                      AND LOWER(sql_statement) NOT LIKE '%query_statistics%'
                    """, Long.class)).isEqualTo(2L);
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        assertThat(taskRepository.count()).isZero();
        org.mockito.Mockito.verifyNoInteractions(acl);
    }

    @Test
    @DirtiesContext
    @DisplayName("取消传播：轮询中取消标志已翻转 → NodeCancelledException（不再等 task）")
    void cancellationPropagatesDuringPolling() {
        WorkflowRun run = newRun();
        WorkflowNodeRun nodeRun = newNodeRun(run, "wnr-gate-9");
        VariableStore variables = new VariableStore();
        AtomicBoolean cancelled = new AtomicBoolean();

        // Set the cancellation flag first. The LOW script still dispatches, but polling must exit on its first pass.
        cancelled.set(true);

        assertThatThrownBy(() -> executor.execute(context(run, nodeRun,
                node("df -h", null), variables, cancelled)))
                .isInstanceOf(NodeCancelledException.class);
    }
}
