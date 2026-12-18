package com.easyshell.server.workflow.engine;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.model.entity.WorkflowNodeRun;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.repository.WorkflowApprovalRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.expression.ExpressionEvaluator;
import com.easyshell.server.workflow.graph.DagValidator;
import com.easyshell.server.workflow.model.WorkflowDefinition;
import com.easyshell.server.workflow.model.WorkflowNode;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@DisplayName("WorkflowEngine 进程内运行态：retryDue 两级清理与变量存储 gauge")
class WorkflowEngineRunStateTest {

    private WorkflowEngine engine;
    private TaskScheduler scheduler;

    @BeforeEach
    void setUp() {
        ObjectMapper objectMapper = new ObjectMapper();
        ExpressionEvaluator evaluator = new ExpressionEvaluator(objectMapper);
        scheduler = mock(TaskScheduler.class);
        engine = new WorkflowEngine(
                mock(WorkflowRunRepository.class), mock(WorkflowNodeRunRepository.class),
                mock(WorkflowApprovalRepository.class), mock(WorkflowVersionRepository.class),
                mock(WorkflowRepository.class), mock(JobRepository.class),
                mock(NodeExecutorRegistry.class), new DagValidator(evaluator), evaluator,
                mock(AttemptAllocator.class), mock(AuditLogService.class), new SensitiveDataFilter(),
                Optional.empty(), mock(ExecutorService.class), scheduler,
                new WorkflowProperties(), objectMapper, mock(PlatformTransactionManager.class));
    }

    @Test
    @DisplayName("retryDue 按 runId 分桶，到点只移除节点，终态清理移除整个 run")
    void retryDueIsBucketedByRunAndCleanupRemovesWholeRun() {
        WorkflowRun run = run("run-retry");
        WorkflowNode check = node("check");

        ReflectionTestUtils.invokeMethod(engine, "scheduleRetry", run, check, 1);

        Map<String, Map<String, Instant>> retryDue = retryDue();
        assertThat(retryDue).containsOnlyKeys(run.getId());
        assertThat(retryDue.get(run.getId())).containsOnlyKeys("check");

        // The scheduled callback removes only this node; the outer bucket belongs to cleanup().
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(callback.capture(), any(Instant.class));
        callback.getValue().run();
        assertThat(retryDue).containsKey(run.getId());
        assertThat(retryDue.get(run.getId())).doesNotContainKey("check");

        WorkflowRun other = run("run-other");
        ReflectionTestUtils.invokeMethod(engine, "scheduleRetry", other, node("check"), 1);
        ReflectionTestUtils.invokeMethod(engine, "scheduleRetry", other, node("notify"), 1);
        assertThat(retryDue.get(other.getId())).containsOnlyKeys("check", "notify");

        ReflectionTestUtils.invokeMethod(engine, "cleanup", run.getId());
        assertThat(retryDue).doesNotContainKey(run.getId()).containsKey(other.getId());

        ReflectionTestUtils.invokeMethod(engine, "cleanup", other.getId());
        assertThat(retryDue).doesNotContainKey(other.getId());
    }

    @Test
    @DisplayName("退避未到期不就绪，到期移除后重新就绪")
    void retryDueGatesNodeScheduling() {
        WorkflowRun run = run("run-due");
        WorkflowNode node = node("check", "llm");
        WorkflowDefinition definition = new WorkflowDefinition();
        definition.setNodes(List.of(node));

        WorkflowNodeRun failed = new WorkflowNodeRun();
        failed.setNodeKey("check");
        failed.setNodeType(node.getType());
        failed.setErrorCode("NODE_TIMEOUT");
        failed.setAttempt(1);
        failed.setStatus("failed");
        failed.setErrorMessage("NODE_TIMEOUT: timed out");
        Map<String, WorkflowNodeRun> latest = Map.of("check", failed);

        ReflectionTestUtils.invokeMethod(engine, "scheduleRetry", run, node, 1);
        assertThat(ready(run, definition, latest)).isEmpty();

        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(callback.capture(), any(Instant.class));
        callback.getValue().run();
        assertThat(ready(run, definition, latest)).extracting(WorkflowNode::getKey).containsExactly("check");
    }

    @Test
    @DisplayName("变量存储 gauge 注册一次并实时反映 map 大小")
    void variableStoreGaugeTracksInMemoryEntries() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        engine.setMetrics(registry);

        Gauge gauge = registry.find("easyshell.workflow.variable.stores").gauge();
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isZero();

        engine.variableStore("run-gauge");
        engine.variableStore("run-gauge");
        assertThat(gauge.value()).isEqualTo(1.0);

        ReflectionTestUtils.invokeMethod(engine, "cleanup", "run-gauge");
        assertThat(gauge.value()).isZero();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Instant>> retryDue() {
        Map<String, Map<String, Instant>> value =
                (Map<String, Map<String, Instant>>) ReflectionTestUtils.getField(engine, "retryDue");
        assertThat(value).isNotNull();
        return value;
    }

    @SuppressWarnings("unchecked")
    private List<WorkflowNode> ready(WorkflowRun run, WorkflowDefinition definition,
                                     Map<String, WorkflowNodeRun> latest) {
        return (List<WorkflowNode>) ReflectionTestUtils.invokeMethod(
                engine, "dagSchedulerFindReady", definition, latest, run.getId());
    }

    private WorkflowRun run(String id) {
        WorkflowRun run = new WorkflowRun();
        run.setId(id);
        return run;
    }

    private WorkflowNode node(String key) {
        return node(key, "llm");
    }

    private WorkflowNode node(String key, String type) {
        WorkflowNode node = new WorkflowNode();
        node.setKey(key);
        node.setType(type);
        node.setRetryMax(2);
        node.setRetryIntervalSec(1);
        return node;
    }
}
