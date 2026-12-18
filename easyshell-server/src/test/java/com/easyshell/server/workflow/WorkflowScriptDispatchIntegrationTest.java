package com.easyshell.server.workflow;

import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.WorkflowNodeRunRepository;
import com.easyshell.server.repository.WorkflowRunProvenanceRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.TaskService;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.workflow.code.CodeExecutionBackend;
import com.easyshell.server.workflow.engine.NodeExecutorRegistry;
import com.easyshell.server.workflow.engine.WorkflowEngine;
import com.easyshell.server.workflow.engine.WorkflowEventBroadcaster;
import com.easyshell.server.workflow.model.NodeType;
import com.easyshell.server.workflow.node.CodeNodeExecutor;
import com.easyshell.server.workflow.node.ScriptExecNodeExecutor;
import com.easyshell.server.workflow.service.WorkflowCodeSampleService;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real workflow, risk gate and persistence; only the Agent transport is simulated. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=warn",
        "easyshell.workflow.engine.min-trigger-interval-sec=0",
        "easyshell.workflow.engine.poll-interval-ms=50",
        "easyshell.workflow.engine.max-concurrent-runs=2"
})
class WorkflowScriptDispatchIntegrationTest extends WorkflowAgentTestSupport {
    private static final String AGENT = "ag-workflow-integration";
    private static final String DEFINITION = """
            {"schemaVersion":1,"defaultOnUpstreamFailure":"skip","onRejection":"abort",
             "variables":{},"nodes":[{"key":"disk","type":"script-exec","name":"disk",
             "position":{"x":0,"y":0},"config":{"script":"df -h",
             "targets":{"mode":"explicit","agentIds":["ag-workflow-integration"]},
             "timeoutSeconds":60}}],"edges":[]}
            """;

    @MockitoBean StringRedisTemplate redis;
    @Autowired AgentWebSocketHandler agentTransport;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired JwtUtils jwt;
    @Autowired TaskService taskService;
    @Autowired TaskRepository tasks;
    @Autowired WorkflowNodeRunRepository nodeRuns;
    @Autowired WorkflowRunRepository runs;
    @Autowired TaskTargetSnapshotRepository snapshots;
    @Autowired WorkflowRunProvenanceRepository provenance;
    @Autowired NodeExecutorRegistry registry;

    @Test
    void runtimeRegistersAllNodeExecutorsAndPublishesToWebSocket(
            @Autowired WorkflowEngine engine, @Autowired WorkflowEventBroadcaster broadcaster) {
        for (NodeType type : NodeType.values()) {
            assertThat(registry.executorFor(type)).as("executor for %s", type).isNotNull();
        }
        assertThat(ReflectionTestUtils.getField(engine, "eventSink")).isSameAs(broadcaster);
    }

    @Test
    void disabledCodeRuntimeHasOneSharedBackendAcrossAllConsumers(
            @Autowired CodeExecutionBackend backend, @Autowired CodeNodeExecutor executor,
            @Autowired WorkflowCodeSampleService samples, @Autowired WorkflowRunProvenanceService runs) {
        assertThat(backend.isAvailable()).isFalse();
        assertThat(ReflectionTestUtils.getField(executor, "workerClient")).isSameAs(backend);
        assertThat(ReflectionTestUtils.getField(samples, "worker")).isSameAs(backend);
        assertThat(ReflectionTestUtils.getField(runs, "codeWorker")).isSameAs(backend);
    }

    @Test
    void lowRiskWorkflowDispatchesAndRequiresRealHostPermissions() throws Exception {
        jdbc.update("UPDATE lite_setup_state SET initialized = 1 WHERE id = 1");
        assertThat(registry.executorFor(NodeType.SCRIPT_EXEC)).isInstanceOf(ScriptExecNodeExecutor.class);
        User owner = user("workflow-owner");
        User otherAccount = user("workflow-other-account");
        String ownerToken = token(owner);
        String otherAccountToken = token(otherAccount);

        var remote = connectAgent(AGENT, owner.getId());

        JsonNode created = body(mvc.perform(post("/api/v1/workflow").header("Authorization", ownerToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"script integration\",\"category\":\"ops\",\"visibility\":\"private\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        long workflowId = created.path("data").path("id").asLong();
        JsonNode draft = body(mvc.perform(put("/api/v1/workflow/{id}/versions/draft", workflowId)
                .header("Authorization", ownerToken).contentType(MediaType.APPLICATION_JSON)
                .content("{\"definition\":" + DEFINITION + ",\"baseVersion\":0,\"expectedAbsent\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
        String publish = "{\"draftId\":" + draft.path("id").asLong() + ",\"baseVersion\":"
                + draft.path("baseVersion").asInt() + ",\"definitionSha256\":\""
                + draft.path("definitionSha256").asText() + "\"}";
        mvc.perform(post("/api/v1/workflow/{id}/publish", workflowId).header("Authorization", ownerToken)
                .contentType(MediaType.APPLICATION_JSON).content(publish))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.estimatedRisk").value("LOW"));
        mvc.perform(get("/api/v1/workflow/{id}", workflowId).header("Authorization", otherAccountToken))
                .andExpect(status().isOk());
        String runId = body(mvc.perform(post("/api/v1/workflow/{id}/runs", workflowId)
                .header("Authorization", ownerToken).contentType(MediaType.APPLICATION_JSON).content("{\"input\":{}}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data").path("id").asText();
        assertThat(runId).startsWith("wfr_");

        Job dispatchedJob = remote.receive("df -h", Duration.ofSeconds(30));
        String jobId = dispatchedJob.getId();
        String taskId = dispatchedJob.getTaskId();
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo(1);
        taskService.reportJobResult(new JobResultRequest(jobId, AGENT, 2, 0, "forged"), "wrong-agent");
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo(1);
        // A bare agent id is not authenticated result evidence, even when it matches the target.
        taskService.reportJobResult(new JobResultRequest(jobId, AGENT, 2, 0, "unauthenticated"), AGENT);
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo(1);
        var other = connectAgent("ag-workflow-other", otherAccount.getId());
        other.reportResult(jobId, "forged by other bound agent");
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM job_send_attempt WHERE job_id=?", String.class, jobId))
                .isEqualTo("SEND_STARTED");
        remote.succeed(dispatchedJob, "simulated result");
        remote.reportResult(jobId, "duplicate must not overwrite result");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(runs.findById(runId).orElseThrow().getStatus()).isEqualTo("succeeded"));

        var node = nodeRuns.findByRunIdAndNodeKeyAndAttempt(runId, "disk", 1).orElseThrow();
        assertThat(node.getStatus()).isEqualTo("succeeded");
        assertThat(node.getTaskId()).isEqualTo(taskId);
        var task = tasks.findById(taskId).orElseThrow();
        assertThat(task.getSource()).isEqualTo("workflow");
        assertThat(task.getStatus()).isEqualTo(2);
        assertThat(task.getSuccessCount()).isEqualTo(1);
        assertThat(task.getFailedCount()).isZero();
        assertThat(task.getCreatedBy()).isEqualTo(owner.getId());
        assertThat(jobs.findByTaskId(taskId)).hasSize(1);
        assertThat(jobs.findById(jobId).orElseThrow().getOutput()).isEqualTo("simulated result");
        assertThat(jobs.findById(jobId).orElseThrow().getStatus()).isEqualTo(2);
        assertThat(agentTransport.dispatchJob(AGENT, dispatchedJob, "df -h", 60, 1L, dispatchedJob.isBoundRequired()))
                .isEqualTo(AgentWebSocketHandler.DispatchOutcome.UNKNOWN);
        remote.assertDispatchCount(1);
        other.assertDispatchCount(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE job_id=?", Integer.class, jobId))
                .isEqualTo(1);
        assertThat(snapshots.findComplete(taskId).orElseThrow().targets())
                .containsExactly(new com.easyshell.server.model.dto.TaskTargetSnapshot.Target(AGENT, 1L));
        assertThat(provenance.findComplete(runId).orElseThrow().taskIds()).containsExactly(taskId);

        mvc.perform(get("/api/v1/workflow/runs/{runId}", runId).header("Authorization", ownerToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.run.status").value("succeeded"));
        mvc.perform(get("/api/v1/workflow/runs/{runId}", runId).header("Authorization", otherAccountToken))
                .andExpect(status().isOk());
    }

    private User user(String name) {
        User user = new User();
        user.setUsername(name);
        user.setEmail(name + "@easyshell.test");
        user.setPassword("{noop}unused");
        user.setStatus(1);
        return users.saveAndFlush(user);
    }

    private String token(User user) {
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", user.getId());
        return "Bearer " + jwt.generateAccessToken(user.getId(), user.getUsername(), 0L);
    }

    private JsonNode body(String json) throws Exception {
        return mapper.readTree(json);
    }
}
