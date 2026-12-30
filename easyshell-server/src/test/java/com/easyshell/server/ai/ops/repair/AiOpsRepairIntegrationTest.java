package com.easyshell.server.ai.ops.repair;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.entity.AiIterationMessage;
import com.easyshell.server.ai.model.vo.PendingApprovalVO;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.ops.AiOpsAutoApproval;
import com.easyshell.server.ai.ops.OpsApprovalWait;
import com.easyshell.server.ai.ops.repair.AiOpsRepairService.RepairReuseBlock;
import com.easyshell.server.ai.orchestrator.ToolOutcome;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.repository.AiIterationMessageRepository;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.service.AiExecutionService;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.ai.service.ContinuationResumer;
import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.ai.ops.OpsStartOrigin;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.model.dto.DispatchProvenance;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.dto.JobResultRequest;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.easyshell.server.monitor.service.MonitorProbeService;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.easyshell.server.websocket.AgentWebSocketHandler.DispatchFailure;
import com.easyshell.server.websocket.AgentWebSocketHandler.DispatchResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision.ALWAYS;
import static com.easyshell.server.ai.ops.repair.AiOpsRepairService.Decision.ONCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

/** Real tool, HTTP, confirmation, task, and receipt stores. The transport never executes a command. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "easyshell.ai.ops.repair-reconcile-ms=3600000"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AiOpsRepairIntegrationTest {
    private static final String SCRIPT = "printf '%s\\n' '{{marker}}'";
    private static final String RENDERED = "printf '%s\\n' 'ops-repair-fixture'";
    private static final String HIGH_SUFFIX = " \"$(date)\"";
    private static final String CONNECTION = "ops-test-agent";
    private static final String METRIC = "used_percent";
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final AtomicLong IDS = new AtomicLong(42500);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL");
        registry.add("spring.datasource.url", () -> url);
    }

    @TestBean DispatchConfirmationHmac dispatchConfirmationHmac;

    static DispatchConfirmationHmac dispatchConfirmationHmac() {
        return new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    }

    @MockitoBean StringRedisTemplate redis;
    @MockitoBean AgentWebSocketHandler agentTransport;
    @MockitoBean AiOpsRepairScope scopeOwner;
    @MockitoBean AiOpsAutoApproval planApproval;
    @MockitoBean ContinuationResumer resumer;
    @Autowired AiChatContinuationService continuations;
    @MockitoSpyBean CommandRiskEngine risks;
    @MockitoSpyBean MonitorProbeService monitor;
    @Autowired AiOpsRepairTools tools;
    @Autowired AiOpsRepairService repairs;
    @Autowired AiOpsRepairResults results;
    @Autowired AiOpsRepairLibrary library;
    @Autowired AiExecutionService executions;
    @Autowired DispatchConfirmationService approvals;
    @Autowired DispatchConfirmationRepository confirmations;
    @Autowired ShellInvocationService invocations;
    @Autowired JobSendLedger ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired UserRepository users;
    @Autowired AgentRepository agents;
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiIterationMessageRepository iterations;
    @Autowired HostIdentityService identities;
    @Autowired JwtUtils jwt;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final LinkedBlockingQueue<Job> sent = new LinkedBlockingQueue<>();
    private final AtomicReference<Runnable> beforeClaim = new AtomicReference<>();

    @BeforeEach
    void transport() {
        doCallRealMethod().when(scopeOwner).resolveAtSend(any());
        doNothing().when(monitor).requestRetest(anyLong(), anyLong(), any());
        when(agentTransport.isAgentConnected(anyString())).thenReturn(true);
        when(agentTransport.dispatchJobDetailed(anyString(), any(Job.class), anyString(), anyInt(), anyLong(), anyBoolean()))
                .thenAnswer(call -> {
                    String agent = call.getArgument(0);
                    Job job = call.getArgument(1);
                    String script = call.getArgument(2);
                    int timeout = call.getArgument(3);
                    long generation = call.getArgument(4);
                    boolean bound = call.getArgument(5);
                    Runnable hook = beforeClaim.getAndSet(null);
                    if (hook != null) hook.run();
                    if (ledger.start(job.getId(), agent, generation, CONNECTION, "BOUND", bound, timeout) == null) {
                        return AgentWebSocketHandler.DispatchResult.notSent(
                                AgentWebSocketHandler.DispatchFailure.CLAIM_REJECTED, generation, generation, "BOUND");
                    }
                    if (!RENDERED.equals(script) && !(RENDERED + HIGH_SUFFIX).equals(script)) {
                        throw new AssertionError("Unexpected script fixture");
                    }
                    sent.add(job);
                    return AgentWebSocketHandler.DispatchResult.sent();
                });
    }

    private enum ClaimFault { CONTENDED, ROTATED, REJECTED, LOST_ACK }

    @ParameterizedTest
    @EnumSource(ClaimFault.class)
    void repairDispatchOnlyDefersAnUnclaimedBusyAdmission(ClaimFault fault) throws Exception {
        var owner = fixture();
        var incident = incident(owner);
        sample(owner, 84, true, -8, -6);
        String pending = propose(incident).admission().confirmationTaskId();
        var calls = new LinkedBlockingQueue<String>();
        doAnswer(call -> {
            Job job = call.getArgument(1);
            calls.add(job.getId());
            if (fault == ClaimFault.REJECTED) {
                return DispatchResult.notSent(DispatchFailure.CLAIM_REJECTED, 1L, 1L, "BOUND");
            }
            if (fault == ClaimFault.ROTATED && calls.size() == 1) {
                transactions.executeWithoutResult(tx -> identities.rotate(identities.lock(owner.agentId())));
            }
            if (fault == ClaimFault.LOST_ACK && calls.size() == 2) {
                // A real committed attempt is visible, but its acknowledgement never reached the writer.
                ledger.start(job.getId(), owner.agentId(), 1, CONNECTION, "BOUND", false, call.getArgument(3));
                return DispatchResult.unknown(DispatchFailure.FENCE_FAILED);
            }
            return DispatchResult.notSent(DispatchFailure.OPS_ADMISSION_BUSY, 1L, 1L, "BOUND");
        }).when(agentTransport).dispatchJobDetailed(eq(owner.agentId()), any(), eq(RENDERED), anyInt(), eq(1L), eq(false));
        String task = approvals.confirm(pending, owner.actor().getId()).getId();
        String job = jdbc.queryForObject("SELECT id FROM job WHERE task_id=?", String.class, task);
        boolean claimed = fault == ClaimFault.LOST_ACK;
        await().atMost(WAIT).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT status FROM job WHERE id=?", Integer.class, job)).isEqualTo(claimed ? JobSendLedger.UNKNOWN : 3));
        assertThat(calls).containsOnly(job);
        switch (fault) {
            case CONTENDED -> assertThat(calls.size()).isBetween(2, 6);
            case ROTATED, REJECTED -> assertThat(calls).hasSize(1);
            case LOST_ACK -> assertThat(calls).hasSize(2);
        }
        assertThat(jdbc.queryForList("SELECT state FROM job_send_attempt WHERE job_id=?", String.class, job))
                .isEqualTo(claimed ? List.of("UNKNOWN") : List.of());
        assertThat(jdbc.queryForObject("SELECT failed_count FROM task WHERE id=?", Integer.class, task))
                .isEqualTo(claimed ? 0 : 1);
        assertThat(sent).isEmpty();
    }

    @Test
    void aRetainedRepairCallbackCannotReadOrWriteThroughAReplacementLaunch() {
        var incident = incident(fixture());
        var binding = incident.binding();
        var callbacks = tools.callbacks(incident.context(), binding.planId(), binding.incidentId(),
                binding.agentId(), binding.generation());
        var status = Arrays.stream(callbacks).filter(c -> "getOpsRepairStatus".equals(c.getToolDefinition().name()))
                .findFirst().orElseThrow();
        var current = scopeOwner.resolve(binding, true).orElseThrow();
        var changed = new DispatchProvenance.Incident(binding.planId(), 1, binding.incidentId(), "other-run");
        var replacement = new AiOpsRepairScope.Scope(changed, "v2", current.startedAt(), current.triggerProbeId(),
                current.triggerMetric(), current.probeVersions(), current.clusterIds());
        when(scopeOwner.resolve(eq(binding), anyBoolean())).thenReturn(Optional.of(replacement));
        assertThatThrownBy(() -> ServerToolInvocation.call("check", incident.context(), "getOpsRepairStatus",
                () -> status.call("{}"))).hasStackTraceContaining("Repair admission changed");
        assertThatThrownBy(() -> reuse(incident, 1)).hasMessage("Repair admission changed");
        assertThat(tools.callbacks(incident.context(), binding.planId(), binding.incidentId(),
                binding.agentId(), binding.generation())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_repair_attempt WHERE incident_id=?",
                Integer.class, binding.incidentId())).isZero();
    }

    @Test
    void repairReadRequiresTheIncidentOwnerEvenBeforeAnAttemptExists() throws Exception {
        var owner = fixture();
        var peer = fixture();
        var incident = incident(owner);
        long id = incident.binding().incidentId();
        String path = "/incidents/" + id + "/repair";
        var empty = get(owner.actor(), path);
        assertThat(empty.statusCode()).isEqualTo(200);
        assertThat(json.readTree(empty.body()).required("data").required("authorizations")).isEmpty();
        assertThat(get(peer.actor(), path).statusCode()).isEqualTo(404);
        assertThat(get(owner.actor(), "/incidents/999999999/repair").statusCode()).isEqualTo(404);

        sample(owner, 84, true, -8, -6);
        var proposal = propose(incident);
        var pending = library.details(owner.actor().getId(), id);
        assertThat(pending.approvalStatus()).isEqualTo("pending");
        assertThat(pending.verification().attemptId()).isEqualTo(proposal.admission().attemptId());
        assertThat(pending.verification().releaseBasis()).isNull();
        var forbidden = get(peer.actor(), path);
        assertThat(forbidden.statusCode()).isEqualTo(404);
        assertThat(forbidden.body()).contains("AI_OPS_INCIDENT_NOT_FOUND").doesNotContain("verification");
        approvals.reject(proposal.admission().confirmationTaskId(), owner.actor().getId());
    }

    @Test
    void peerCanReplayPreUpgradeHistoryButNotPrivateToolPayloads() throws Exception {
        var incident = incident(fixture());
        var peer = fixture().actor();
        String session = incident.binding().sessionId();
        String run = UUID.randomUUID().toString();
        // Seed the old wire format directly, bypassing all current writer-side filters.
        jdbc.update("""
                INSERT INTO ai_chat_message(session_id,role,content,process_data,created_at)
                VALUES (?,'assistant','shared answer',?,CURRENT_TIMESTAMP)
                """, session, """
                {"serverSegments":[{"kind":"tool","toolCallId":"status","toolName":"getOpsRepairStatus",
                  "toolResult":"PRIVATE-status","partStatus":"COMPLETED"}],
                 "toolCalls":[{"toolName":"pinExperience","toolArgs":"PRIVATE-pin"}]}
                """);
        long message = jdbc.queryForObject("SELECT id FROM ai_chat_message WHERE session_id=?", Long.class, session);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                  content,content_truncated,events_json,finished,assistant_message_id)
                VALUES (?,?,'COMPLETED',1,2,'shared answer',FALSE,?,TRUE,?)
                """, run, session, """
                [{"sequence":0,"event":{"type":"RECOVERY_SNAPSHOT","presentationEvents":[
                  {"type":"STEER_ADMITTED","segments":[{"kind":"tool","toolName":"pinExperience",
                    "toolArgs":"PRIVATE-sealed","toolCallId":"sealed"}]},
                  {"type":"TOOL_RESULT","toolName":"listOpsRepairExperience","toolResult":"PRIVATE-display"}]}},
                 {"sequence":1,"event":{"type":"TOOL_CALL","toolName":"reuseOpsRepair",
                    "toolArgs":"PRIVATE-grant","callId":"reuse"}},
                 {"sequence":2,"event":{"type":"TOOL_RESULT","toolName":"reuseOpsRepair",
                    "toolResult":"PRIVATE-error","callId":"reuse"}}]
                """, message);
        jdbc.update("""
                INSERT INTO ai_iteration_message(session_id,iteration,role,tool_name,content,tool_args,tool_result)
                VALUES (?,1,'tool_result','getOpsRepairStatus','PRIVATE-content','PRIVATE-args','PRIVATE-result')
                """, session);
        var call = new AiIterationMessage();
        call.setSessionId(session);
        call.setIteration(2);
        call.setRole("tool_call");
        call.setToolName("pinExperience");
        call.setToolArgs("PRIVATE-new");
        iterations.saveAndFlush(call);
        assertThat(jdbc.queryForObject("SELECT tool_args FROM ai_iteration_message WHERE id=?",
                String.class, call.getId())).isNull();

        String base = "/chat/sessions/" + session;
        var recovery = getAi(peer, base + "/recovery");
        assertThat(recovery.statusCode()).isEqualTo(200);
        assertThat(recovery.body()).contains("shared answer", "serverSegments", "toolCalls", "pinExperience",
                "getOpsRepairStatus", "listOpsRepairExperience", "sealed", "reuseOpsRepair").doesNotContain("PRIVATE-");
        var recovered = json.readTree(recovery.body()).required("data");
        assertThat(recovered.required("run").required("presentationEvents").size()).isEqualTo(2);
        assertThat(recovered.required("messages").required(0).required("segments").required(0)
                .required("toolCallId").asText()).isEqualTo("status");
        var replay = getAi(peer, "/chat/runs/" + run + "/events");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.body()).contains("TOOL_CALL", "TOOL_RESULT", "reuseOpsRepair").doesNotContain("PRIVATE-");
        var trace = getAi(peer, base + "/trace");
        assertThat(trace.statusCode()).isEqualTo(200);
        assertThat(trace.body()).contains("pinExperience", "getOpsRepairStatus").doesNotContain("PRIVATE-");
    }

    @Test
    void unpublishedAssetIsUnavailableForPreviewAndProposal() throws Exception {
        var viewer = fixture();
        var incident = incident(viewer);
        long assetId = IDS.incrementAndGet();
        var execution = new AiOpsRepairStore.Execution(RENDERED, "shell", Map.of(), null, null);
        jdbc.update("""
                INSERT INTO ai_ops_repair_asset(id,digest,execution_digest,execution_json) VALUES (?,?,?,?)
                """, assetId, UUID.randomUUID().toString(), UUID.randomUUID().toString(), json.writeValueAsString(execution));
        assertThat(get(viewer.actor(), "/script-versions/" + assetId).statusCode()).isEqualTo(404);
        var copy = new AiOpsRepairService.Proposal("Copy", "Measured threshold exceeded", null, null,
                assetId, null, null, List.of(), List.of());
        assertThatThrownBy(() -> repairs.propose(incident.context(), incident.binding(), UUID.randomUUID().toString(), copy))
                .hasMessage("Verified repair version unavailable");
        assertThat(library.details(viewer.actor().getId(), incident.binding().incidentId()).verification()).isNull();
    }

    @Test
    void planApprovalUsesTheCommittedDecisionAndRejectsIncompleteOrConflictingAudit() throws Exception {
        var owner = fixture();
        var incident = incident(owner);
        long actor = owner.actor().getId();
        long id = incident.binding().incidentId();
        sample(owner, 84, true, -8, -6);
        var proposal = propose(incident);
        String pending = proposal.admission().confirmationTaskId();
        var payload = OpsApprovalWait.payload(incident.context().links(), proposal.invocation(), "proposeOpsRepair");
        String wait = continuations.createWaiting(incident.context().sessionId(), actor, proposal.run(), "MAIN",
                "RISK_CONFIRMATION", pending, "call", "proposeOpsRepair", payload, "test", null);
        // Force the last guard independently of the plan eligibility query.
        when(planApproval.allows(argThat(c -> pending.equals(c.getPendingTaskId())), any())).thenReturn(true);
        assertThat(jdbc.update("UPDATE ai_chat_continuation SET payload_version=99 WHERE id=?", wait)).isOne();
        assertThatThrownBy(() -> approvals.confirmForOpsPlan(pending, actor))
                .isInstanceOf(BusinessException.class).hasMessage("AUTO_APPROVE_WAIT_CHANGED");
        assertThat(continuations.find(wait).state()).isEqualTo("WAITING");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM dispatch_confirmation c JOIN ai_ops_repair_attempt a
                    ON a.pending_task_id=c.pending_task_id AND a.state='PENDING' AND a.dispatched_task_id IS NULL
                WHERE c.pending_task_id=? AND c.status='pending' AND c.consumed_at IS NULL AND c.dispatched_task_id IS NULL
                """, Integer.class, pending)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_input WHERE source_ref=?", Integer.class, pending)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?", Integer.class, owner.agentId())).isZero();
        assertThat(jdbc.queryForList("""
                SELECT result FROM audit_log WHERE resource_id=? AND action IN
                    ('DISPATCH_CONFIRMATION_APPROVE','DISPATCH_CONFIRMATION_AUTO_APPROVE')
                """, String.class, pending)).containsExactly("failed");
        assertThat(sent).isEmpty();
        assertThat(jdbc.update("UPDATE ai_chat_continuation SET payload_version=? WHERE id=?", payload.payloadVersion(), wait)).isOne();
        approvals.confirmForOpsPlan(pending, actor);
        assertThat(continuations.find(wait).state()).isEqualTo("READY");
        org.mockito.Mockito.verify(resumer).tryResume(wait);
        Job job = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(job).isNotNull();
        assertThat(ledger.result(receipt(job, 1), owner.agentId(), 1, CONNECTION)).isTrue();
        results.reconcile();
        var detail = library.details(actor, id);
        assertThat(detail.authorizations()).isEmpty();
        assertThat(detail.approvalStatus()).isEqualTo("approved");
        assertThat(detail.verification().releaseBasis()).isEqualTo("PLAN_AUTO_APPROVAL");

        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertThat(jdbc.update("""
                    UPDATE audit_log SET detail=NULL WHERE resource_id=? AND action='DISPATCH_CONFIRMATION_AUTO_APPROVE'
                    """, pending)).isOne();
            assertThat(library.details(actor, id).verification().releaseBasis()).isEqualTo("AMBIGUOUS");
        });
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertThat(jdbc.update("""
                    DELETE FROM audit_log WHERE resource_id=? AND action='DISPATCH_CONFIRMATION_APPROVE' AND result='success'
                    """, pending)).isOne();
            assertThat(library.details(actor, id).verification().releaseBasis()).isEqualTo("UNKNOWN");
        });
        assertThat(library.details(actor, id).verification().releaseBasis()).isEqualTo("PLAN_AUTO_APPROVAL");
    }

    @Test
    void historicReviewsRemainReadableButOnlyTheActiveExactRootMayRunLiveChecks() throws Exception {
        var fixture = fixture();
        var incident = incident(fixture);
        sample(fixture, 84, true, -8, -6);
        var pending = propose(incident).admission().confirmationTaskId();
        var binding = incident.binding();
        var target = new com.easyshell.server.model.dto.TaskTargetSnapshot.Target(binding.agentId(), binding.generation());
        var risk = approvals.summary(pending).intent().riskLevel();
        var expired = new AiOpsRepairService.ReviewRequest(binding.sessionId(), binding.actorId(), risk, target, false);
        org.mockito.Mockito.clearInvocations(scopeOwner);
        for (var different : List.of(
                new AiOpsRepairService.ReviewRequest("another", binding.actorId(), risk, target, true),
                new AiOpsRepairService.ReviewRequest(binding.sessionId(), binding.actorId() + 1, risk, target, true),
                new AiOpsRepairService.ReviewRequest(binding.sessionId(), binding.actorId(), risk,
                        new com.easyshell.server.model.dto.TaskTargetSnapshot.Target(binding.agentId(), 2), true))) {
            assertThat(repairs.reviews(Map.of(pending, different))).isEmpty();
        }
        var historical = repairs.reviews(Map.of(pending, expired)).get(pending);
        assertThat(historical.eligible()).isFalse();
        assertThat(historical.repairReuseBlock()).isNull();
        assertThat(historical.repairEvidence().prerequisites()).hasSize(2);
        jdbc.execute("SET QUERY_STATISTICS TRUE");
        try {
            assertHistoricBatch(pending, expired, historical);
        } finally {
            jdbc.execute("SET QUERY_STATISTICS FALSE");
        }
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertThat(jdbc.update("UPDATE ai_ops_repair_attempt SET active_incident_id=NULL WHERE pending_task_id=?", pending)).isOne();
            assertThat(pending(incident).repairReuseBlock()).isEqualTo(RepairReuseBlock.SCOPE_CHANGED);
        });
        org.mockito.Mockito.verifyNoInteractions(scopeOwner);
        assertThat(pending(incident).eligible()).isTrue();
        org.mockito.Mockito.verify(scopeOwner).resolve(binding, true);
        assertThat(sent).isEmpty();
    }

    private void assertHistoricBatch(String pending, AiOpsRepairService.ReviewRequest expired,
                                     AiOpsRepairService.ApprovalReview historical) {
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("""
                    INSERT INTO ai_ops_repair_attempt(incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                        generation,scope_revision,state,intent_json,before_json,pending_task_id)
                    SELECT incident_id,CONCAT('old-inv-',x),plan_id,session_id,actor_id,agent_id,generation,
                           scope_revision,'EXPIRED',intent_json,before_json,CONCAT('old-task-',x)
                    FROM ai_ops_repair_attempt CROSS JOIN SYSTEM_RANGE(1,501) AS numbers(x) WHERE pending_task_id=?
                    """, pending);
            var history = new java.util.LinkedHashMap<String, AiOpsRepairService.ReviewRequest>();
            for (int i = 1; i <= 501; i++) history.put("old-task-" + i, expired);
            assertThat(repairs.reviews(history)).hasSize(501).allSatisfy((id, row) -> assertThat(row).isEqualTo(historical));
            assertThat(jdbc.queryForObject("""
                    SELECT SUM(execution_count) FROM information_schema.query_statistics
                    WHERE LOWER(sql_statement) LIKE '%from ai_ops_repair_attempt a join ai_ops_incident%'
                    """, Long.class)).isEqualTo(2L);
        });
    }

    @Test
    void alwaysActivatesOnlyOnExactReceiptAndIndependentAfterSampleAndReusesWithoutHumanAudit() throws Exception {
        var fixture = fixture();
        var incident = incident(fixture);
        sample(fixture, 84, true, -8, -6);
        var proposal = propose(incident);
        assertThat(proposal.status()).isEqualTo("WAITING_CONFIRMATION");
        var approval = pending(incident);
        assertThat(approval.riskLevel()).isEqualTo("MEDIUM");
        assertThat(approval.eligible()).isTrue();
        assertThat(approval.repairReuseBlock()).isNull();
        assertThat(approval.repairEvidence().prerequisites()).hasSize(2);
        assertThat(invocations.approvalTaskId(incident.context(), proposal.run(), proposal.invocation(), "proposeOpsRepair"))
                .isEqualTo(proposal.admission().confirmationTaskId());
        assertThatThrownBy(() -> approvals.confirmAutomatically(proposal.admission().confirmationTaskId(),
                fixture.actor().getId(), incident.binding().sessionId(), 1L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("personal");
        assertThat(approve(fixture.actor(), proposal.admission(), ALWAYS).statusCode()).isEqualTo(200);
        Job first = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(first).isNotNull();
        assertThat(jdbc.queryForList("""
                SELECT i.decision FROM ai_chat_input i
                JOIN ai_chat_shell_invocation v ON v.session_id=i.session_id AND v.actor_user_id=i.execution_user_id
                    AND v.origin_run_id=i.run_id AND v.approval_task_id=i.source_ref
                JOIN dispatch_confirmation c ON c.pending_task_id=i.source_ref AND c.dispatched_task_id=?
                WHERE v.invocation_id=? AND i.session_id=? AND i.source_ref=? AND i.requested_by=?
                    AND i.input_kind='APPROVAL' AND i.delivery='DECISION' AND i.continuation_id IS NULL
                """, String.class, first.getTaskId(), proposal.invocation(), incident.binding().sessionId(),
                proposal.admission().confirmationTaskId(), fixture.actor().getId())).containsExactly("ALWAYS");
        var pending = library.details(fixture.actor().getId(), incident.binding().incidentId());
        assertThat(pending.verification().releaseBasis()).isEqualTo("PERSONAL_CONFIRMATION");
        long authorizationId = pending.authorizations().get(0).id();
        assertThat(pending.authorizations().get(0).status()).isEqualTo("PENDING");
        var wrong = receipt(first, 0);
        assertThat(ledger.result(wrong, fixture.agentId(), 1, "wrong-connection")).isFalse();
        results.reconcile();
        assertThat(state(proposal)).isEqualTo("DISPATCHED");
        assertThat(ledger.result(wrong, fixture.agentId(), 1, CONNECTION)).isTrue();
        sample(fixture, 60, true, -1, 0); // Run started before the receipt.
        results.reconcile();
        assertThat(state(proposal)).isEqualTo("VERIFYING");
        sample(fixture, 75, true, 0, 0); // Independent, but still above the frozen recovery target.
        results.reconcile();
        assertThat(state(proposal)).isEqualTo("VERIFYING");
        sample(fixture, 60, true, 0, 0);
        results.reconcile();
        assertThat(state(proposal)).isEqualTo("VERIFYING");
        when(scopeOwner.resolve(incident.binding(), true)).thenReturn(Optional.empty());
        results.reconcile();
        results.reconcile();
        assertThat(state(proposal)).isEqualTo("VERIFIED");
        var detail = library.details(fixture.actor().getId(), incident.binding().incidentId());
        assertThat(detail.authorizations().get(0).status()).isEqualTo("ACTIVE");
        var response = get(fixture.actor(), "/incidents/" + incident.binding().incidentId() + "/repair");
        assertThat(response.statusCode()).isEqualTo(200);
        var ownerDetail = json.readTree(response.body()).required("data");
        assertThat(ownerDetail.required("authorizations").required(0).required("id").asLong()).isEqualTo(authorizationId);
        var evidence = ownerDetail.required("verification");
        assertThat(evidence.required("atSend").get(0).required("value").asDouble()).isEqualTo(84);
        assertThat(evidence.required("after").get(0).required("value").asDouble()).isEqualTo(60);
        var proof = detail.verification();
        Map.of("before", proof.before(), "atSend", proof.atSend(), "after", proof.after()).forEach((stage, samples) -> {
            assertThat(samples).isNotEmpty();
            for (int i = 0; i < samples.size(); i++) {
                var sample = evidence.required(stage).required(i);
                assertThat(sample.required("startedAt").asText()).isEqualTo(StorageTime.iso(samples.get(i).startedAt()));
                assertThat(sample.required("observedAt").asText()).isEqualTo(StorageTime.iso(samples.get(i).observedAt()));
            }
        });
        var experience = library.list(fixture.actor().getId()).stream()
                .filter(row -> Objects.equals(row.incidentId(), incident.binding().incidentId())).toList();
        assertThat(experience).hasSize(1);
        var referencesForModel = readTool(incident, "listOpsRepairExperience");
        assertThat(referencesForModel.required("experiences").required(0).required("id").asLong())
                .isEqualTo(experience.get(0).id());
        assertThat(referencesForModel.required("experiences").required(0).required("createdAt").asText())
                .isEqualTo(StorageTime.iso(experience.get(0).createdAt()));
        var statusForModel = readTool(incident, "getOpsRepairStatus");
        for (String field : List.of("before", "atSend", "after", "receiptAt")) {
            assertThat(statusForModel.required("verification").required(field)).isEqualTo(evidence.required(field));
        }
        assertThat(statusForModel.required("verification").required("status").asText()).isEqualTo("VERIFIED");
        assertThat(jdbc.queryForObject("SELECT content FROM script WHERE id=?", String.class, experience.get(0).scriptId()))
                .isEqualTo(RENDERED);
        assertThat(jdbc.queryForObject("SELECT description FROM script WHERE id=?", String.class, experience.get(0).scriptId()))
                .doesNotContain("incident ");
        checkUnavailableReferences(incident, experience.get(0));

        var recurrence = incident(fixture);
        long experienceId = readTool(recurrence, "listOpsRepairExperience")
                .required("experiences").required(0).required("id").asLong();
        assertThatThrownBy(() -> reuse(recurrence, authorizationId)).hasMessageContaining("prerequisite");
        assertThatThrownBy(() -> reuseTool(recurrence, "experienceId", experienceId)).hasStackTraceContaining("prerequisite");
        sample(fixture, 84, true, 0, 0);
        assertThatThrownBy(() -> reuseTool(recurrence, "authorizationId", authorizationId)).isInstanceOf(RuntimeException.class);
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("UPDATE ai_ops_repair_consent_cutover SET last_legacy_id=? WHERE id=1", authorizationId);
            var retired = library.details(fixture.actor().getId(), incident.binding().incidentId());
            assertThat(retired.authorizations().get(0).status()).isEqualTo("INACTIVE");
            assertThat(retired.verification().releaseBasis()).isEqualTo("PERSONAL_CONFIRMATION");
            assertThat(retired.scriptVersion()).isEqualTo(detail.scriptVersion());
            assertThatThrownBy(() -> reuse(recurrence, authorizationId)).hasMessageContaining("inactive");
            assertThatThrownBy(() -> reuseTool(recurrence, "experienceId", experienceId))
                    .hasStackTraceContaining("not eligible for reuse");
        });
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("UPDATE ai_ops_repair_authorization SET generation=generation+1 WHERE id=?", authorizationId);
            assertThatThrownBy(() -> reuseTool(recurrence, "experienceId", experienceId))
                    .hasStackTraceContaining("not eligible for reuse");
        });
        assertThat(sent).isEmpty();
        var reused = reuseTool(recurrence, "experienceId", experienceId);
        assertThat(reused.status()).isEqualTo("DISPATCHED");
        assertThat(library.awaitingVerification(recurrence.binding(), reused.attemptId())).isTrue();
        assertThat(library.awaitingVerification(incident.binding(), reused.attemptId())).isFalse();
        assertThat(jdbc.queryForObject("SELECT authorization_id FROM ai_ops_repair_attempt WHERE id=?",
                Long.class, reused.attemptId())).isEqualTo(authorizationId);
        Job second = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(second).isNotNull();
        assertThat(second.getTaskId()).isEqualTo(reused.taskId());
        assertThat(jdbc.queryForObject("SELECT source FROM task WHERE id=?", String.class, second.getTaskId())).isEqualTo("ai_ops");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dispatch_confirmation WHERE dispatched_task_id=?",
                Long.class, second.getTaskId())).isZero();
        var reusedDetail = library.details(fixture.actor().getId(), recurrence.binding().incidentId());
        assertThat(reusedDetail.verification().releaseBasis()).isEqualTo("REUSE_AUTHORIZATION");
        assertThat(readTool(recurrence, "getOpsRepairStatus").required("verification").required("taskId").asText())
                .isEqualTo(second.getTaskId());
        assertThatThrownBy(() -> reuse(recurrence, authorizationId)).hasMessageContaining("existing repair");
        ledger.unknown(second.getId());
        results.reconcile();
        assertThat(library.awaitingVerification(recurrence.binding(), reused.attemptId())).isFalse();
        assertThat(library.details(fixture.actor().getId(), recurrence.binding().incidentId()).verification().status())
                .isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> reuse(incident(fixture), authorizationId)).hasMessageContaining("unresolved result");
        assertThat(sent).isEmpty();

        var differentHost = incident(fixture());
        var other = differentHost.fixture();
        long peer = other.actor().getId();
        assertThat(get(other.actor(), "/incidents/" + incident.binding().incidentId() + "/repair").statusCode()).isEqualTo(404);
        assertThatThrownBy(() -> library.revoke(peer, authorizationId)).hasMessage("Personal authorization required");
        assertThatThrownBy(() -> reuse(differentHost, authorizationId)).hasMessageContaining("does not apply");
        assertThatThrownBy(() -> reuseTool(differentHost, "experienceId", experienceId))
                .hasStackTraceContaining("not eligible for reuse");
        library.revoke(fixture.actor().getId(), authorizationId);
        assertThatThrownBy(() -> reuse(incident(fixture), authorizationId)).hasMessageContaining("inactive");
        assertThatThrownBy(() -> reuseTool(incident(fixture), "experienceId", experienceId))
                .hasStackTraceContaining("not eligible for reuse");

        library.share(incident.context(), incident.binding(), experience.get(0).id(), AiOpsRepairLibrary.ScopeKind.CLUSTER, 88L,
                "Cluster reference", "May investigate the same threshold");
        library.share(incident.context(), incident.binding(), experience.get(0).id(), AiOpsRepairLibrary.ScopeKind.GENERAL, null,
                "General reference", "Check independent evidence");
        var references = library.references(differentHost.context(), differentHost.binding());
        assertThat(json.valueToTree(references).has("authorizations")).isFalse();
        assertThat(references.experiences()).extracting(AiOpsRepairLibrary.Experience::scope)
                .containsExactly(AiOpsRepairLibrary.ScopeKind.CLUSTER, AiOpsRepairLibrary.ScopeKind.GENERAL);
        assertThat(references.experiences()).allSatisfy(item -> {
            assertThat(item.incidentId()).isNull();
            assertThat(item.scriptVersion()).isEqualTo(detail.scriptVersion());
        });
        var shared = library.list(peer).stream().filter(row -> fixture.agentId().equals(row.verifiedHostIds().get(0))).toList();
        assertThat(shared).hasSize(3).allSatisfy(item -> {
            assertThat(json.valueToTree(item).has("incidentId")).isFalse();
            assertThat(item.scriptVersion()).isEqualTo(detail.scriptVersion());
        });
        assertThat(library.version(peer, detail.scriptVersion()).scriptPreview()).isEqualTo(RENDERED);

        sample(other, 84, true, 0, 0);
        var copy = repairs.propose(differentHost.context(), differentHost.binding(), UUID.randomUUID().toString(),
                new AiOpsRepairService.Proposal("Copied repair", "Measured threshold exceeded", null, null,
                        references.experiences().get(0).scriptVersion(), null, null,
                        List.of(new AiOpsRepairEvidence.Condition(other.probeId(), METRIC, AiOpsRepairEvidence.Operator.GT, 80)),
                        List.of(new AiOpsRepairEvidence.Condition(other.probeId(), METRIC, AiOpsRepairEvidence.Operator.LT, 70))));
        assertThat(copy.status()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(sent).isEmpty();
        assertThat(approve(other.actor(), copy, ONCE).statusCode()).isEqualTo(200);
        Job copied = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(copied).isNotNull();
        assertThat(ledger.result(receipt(copied, 0), other.agentId(), 1, CONNECTION)).isTrue();
        sample(other, 60, true, 0, 0);
        when(scopeOwner.resolve(differentHost.binding(), true)).thenReturn(Optional.empty());
        results.reconcile();
        var copiedDetail = library.details(other.actor().getId(), differentHost.binding().incidentId());
        assertThat(copiedDetail.verification().status()).isEqualTo("VERIFIED");
        assertThat(copiedDetail.verification().releaseBasis()).isEqualTo("PERSONAL_CONFIRMATION");
        assertThat(copiedDetail.scriptVersion()).isEqualTo(detail.scriptVersion());
        assertThat(copiedDetail.authorizations()).isEmpty();
        var noGrant = incident(other);
        sample(other, 84, true, 0, 0);
        var listed = readTool(noGrant, "listOpsRepairExperience").required("experiences");
        assertThat(listed.required(0).required("scope").asText()).isEqualTo("HOST");
        for (var item : listed) {
            var result = captureReuse(noGrant, "experienceId", item.required("id").asLong());
            assertThat(result.failure()).hasStackTraceContaining("not eligible for reuse");
            assertThat(result.outcome().status()).isEqualTo(ToolOutcome.Status.REJECTED);
            assertThat(result.outcome().code()).isEqualTo("REPAIR_REUSE_NOT_GRANTED");
        }
        assertThat(library.details(peer, noGrant.binding().incidentId()).verification()).isNull();
        var fresh = propose(noGrant).admission();
        assertThat(fresh.status()).isEqualTo("WAITING_CONFIRMATION");
        assertThat(library.awaitingVerification(noGrant.binding(), fresh.attemptId())).isFalse();
        assertThat(fresh.confirmationTaskId()).isNotBlank().isNotEqualTo(copy.confirmationTaskId());
        assertThat(fresh.taskId()).isNull();
        assertThat(sent).isEmpty();
    }

    private void checkUnavailableReferences(Incident incident, AiOpsRepairLibrary.Experience experience) {
        long actor = incident.binding().actorId();
        long id = incident.binding().incidentId();
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("DELETE FROM ai_ops_incident WHERE id=?", id);
            var item = library.list(actor).stream().filter(row -> row.id() == experience.id()).findFirst().orElseThrow();
            assertThat(item.incidentId()).isNull();
            assertThat(library.version(actor, item.scriptVersion()).scriptPreview()).isEqualTo(RENDERED);
            assertThatThrownBy(() -> library.details(actor, id)).hasMessage("AI_OPS_INCIDENT_NOT_FOUND");
        });
        transactions.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("DELETE FROM ai_ops_repair_asset WHERE id=?", experience.scriptVersion());
            var item = library.list(actor).stream().filter(row -> row.id() == experience.id()).findFirst().orElseThrow();
            assertThat(item.scriptVersion()).isNull();
            assertThat(item.scriptId()).isNull();
            var detail = library.details(actor, id);
            assertThat(detail.scriptVersion()).isNull();
            assertThat(detail.authorizations()).singleElement().satisfies(grant -> assertThat(grant.scriptVersion()).isNull());
        });
    }

    @Test
    void lateVerificationCannotRenewOldConsentAndQueuedReuseChecksTheCutoverAtSend() throws Exception {
        var fixture = fixture();
        long actor = fixture.actor().getId();
        var original = incident(fixture);
        sample(fixture, 84, true, -8, -6);
        var first = propose(original);
        assertThat(approve(fixture.actor(), first.admission(), ALWAYS).statusCode()).isEqualTo(200);
        var pending = library.details(actor, original.binding().incidentId()).authorizations().get(0);
        String cutoff = "UPDATE ai_ops_repair_consent_cutover SET last_legacy_id=? WHERE id=1";
        long previous = jdbc.queryForObject("SELECT last_legacy_id FROM ai_ops_repair_consent_cutover WHERE id=1", Long.class);
        try {
            Job firstJob = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(firstJob).isNotNull();
            jdbc.update(cutoff, pending.id());
            var historical = verifyReceipt(original, firstJob);
            assertThat(historical.verification().releaseBasis()).isEqualTo("PERSONAL_CONFIRMATION");
            assertThat(historical.authorizations().get(0).status()).isEqualTo("INACTIVE");
            assertThat(jdbc.queryForObject("SELECT state FROM ai_ops_repair_authorization WHERE id=?",
                    String.class, pending.id())).isEqualTo("INACTIVE");

            var next = incident(fixture);
            sample(fixture, 84, true, 0, 0);
            assertThatThrownBy(() -> reuse(next, pending.id())).hasMessageContaining("inactive");
            var newDecision = propose(next);
            assertThat(approve(fixture.actor(), newDecision.admission(), ALWAYS).statusCode()).isEqualTo(200);
            Job nextJob = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertThat(nextJob).isNotNull();
            var fresh = verifyReceipt(next, nextJob);
            var grant = fresh.authorizations().get(0);
            assertThat(grant.status()).isEqualTo("ACTIVE");
            assertThat(grant.id()).isGreaterThan(pending.id());
            assertThat(fresh.scriptVersion()).isEqualTo(historical.scriptVersion());

            var queued = incident(fixture);
            sample(fixture, 84, true, 0, 0);
            beforeClaim.set(() -> jdbc.update(cutoff, grant.id()));
            assertThat(reuse(queued, grant.id()).status()).isEqualTo("DISPATCHED");
            await().atMost(WAIT).untilAsserted(() -> {
                results.reconcile();
                var detail = library.details(actor, queued.binding().incidentId());
                assertThat(detail.verification().status()).isEqualTo("FAILED");
                assertThat(detail.verification().atSend()).isNull();
            });
            assertThat(sent).isEmpty();
        } finally {
            jdbc.update(cutoff, previous);
        }
    }

    private AiOpsRepairLibrary.Detail verifyReceipt(Incident incident, Job job) {
        var fixture = incident.fixture();
        assertThat(ledger.result(receipt(job, 0), fixture.agentId(), 1, CONNECTION)).isTrue();
        sample(fixture, 60, true, 0, 0);
        when(scopeOwner.resolve(incident.binding(), true)).thenReturn(Optional.empty());
        results.reconcile();
        var detail = library.details(fixture.actor().getId(), incident.binding().incidentId());
        assertThat(detail.verification().status()).isEqualTo("VERIFIED");
        return detail;
    }

    @Test
    void changedEvidenceAndExpiryBlockReuseAndDispatchRechecksAtClaim() throws Exception {
        var fixture = fixture();
        var incident = incident(fixture);
        sample(fixture, 85, false, -7, -6);
        assertThatThrownBy(() -> propose(incident)).hasMessageContaining("verified sample");
        sample(fixture, 85, true, -5, -4);
        var stale = propose(incident);
        sample(fixture, 60, true, -3, -2);
        assertBlocked(incident, stale, RepairReuseBlock.SCOPE_CHANGED);
        assertThat(approve(fixture.actor(), stale.admission(), ONCE).statusCode()).isEqualTo(409);
        assertThat(state(stale)).isEqualTo("PENDING");
        approvals.reject(stale.admission().confirmationTaskId(), fixture.actor().getId());
        assertThat(state(stale)).isEqualTo("REJECTED");

        sample(fixture, 85, true, -1, 0);
        var expired = propose(incident);
        transactions.executeWithoutResult(tx -> {
            var c = confirmations.lockByPendingTaskId(expired.admission().confirmationTaskId()).orElseThrow();
            c.setCreatedAt(c.getCreatedAt().minusHours(1));
            c.setExpiresAt(c.getCreatedAt().plusMinutes(15));
            c.setIntentHmac(dispatchConfirmationHmac.sign(c));
        });
        assertThat(approve(fixture.actor(), expired.admission(), ALWAYS).statusCode()).isEqualTo(409);
        approvals.expirePending();
        assertThat(state(expired)).isEqualTo("EXPIRED");
        var view = pending(incident);
        assertThat(view.canConfirm()).isFalse();
        assertThat(view.eligible()).isFalse();
        assertThat(view.repairReuseBlock()).isNull();
        assertThat(view.repairEvidence()).isNotNull();
        assertThat(sent).isEmpty();

        var blockedAtClaim = propose(incident);
        beforeClaim.set(() -> sample(fixture, 60, true, 0, 0));
        assertThat(approve(fixture.actor(), blockedAtClaim.admission(), ONCE).statusCode()).isEqualTo(200);
        await().atMost(WAIT).untilAsserted(() -> {
            results.reconcile();
            assertThat(state(blockedAtClaim)).isEqualTo("FAILED");
        });
        assertThat(sent).isEmpty();
        assertThat(library.details(fixture.actor().getId(), incident.binding().incidentId()).authorizations()).isEmpty();
    }

    @Test
    void revocationDuringQueueWaitPreventsTheFirstSend() throws Exception {
        var fixture = fixture();
        var incident = incident(fixture);
        sample(fixture, 84, true, -8, -6);
        var proposal = propose(incident, "echo '{{marker}}'");
        var view = pending(incident);
        assertThat(view.riskLevel()).isEqualTo("LOW");
        assertThat(view.eligible()).isTrue();
        assertThat(json.valueToTree(view).has("repairReuseBlock")).isFalse();
        beforeClaim.set(() -> {
            long actor = fixture.actor().getId();
            var grant = library.details(actor, incident.binding().incidentId()).authorizations().get(0);
            library.revoke(actor, grant.id());
        });
        assertThat(approve(fixture.actor(), proposal.admission(), ALWAYS).statusCode()).isEqualTo(200);
        await().atMost(WAIT).untilAsserted(() -> {
            results.reconcile();
            assertThat(state(proposal)).isEqualTo("FAILED");
        });
        var detail = library.details(fixture.actor().getId(), incident.binding().incidentId());
        assertThat(detail.authorizations().get(0).status()).isEqualTo("REVOKED");
        assertThat(detail.verification().atSend()).isNull();
        assertThat(sent).isEmpty();
    }

    @Test
    void repeatingTheTriggerCollectorDoesNotEstablishAnIndependentCause() throws Exception {
        var duplicate = fixture();
        jdbc.update("UPDATE monitor_probe SET script_content=? WHERE id=?",
                MonitorReadOnlyProbeScripts.script(MonitorReadOnlyProbeScripts.DISK_ROOT_PERCENT), duplicate.diagnosticProbeId());
        var incident = incident(duplicate);
        sample(duplicate, 84, true, -8, -6);
        assertBlocked(incident, propose(incident), RepairReuseBlock.INDEPENDENT_CAUSE_REQUIRED);
    }

    @Test
    void newlyHighRiskInvalidatesAnEarlierEligibleReview() throws Exception {
        var incident = incident(fixture());
        sample(incident.fixture(), 84, true, -8, -6);
        var proposal = propose(incident);
        assertThat(pending(incident).eligible()).isTrue();
        doReturn(RiskAssessment.of(RiskLevel.HIGH, List.of())).when(risks).assessScript(RENDERED);
        assertBlocked(incident, proposal, RepairReuseBlock.RISK_NOT_REUSABLE);
        var history = approvalRows(incident.fixture().actor(), incident, "/approval-history");
        assertThat(history.required(0).has("repairReuseBlock")).isFalse();
    }

    @Test
    void signedHighRiskRemainsOneTimeEvenAfterVerificationAndOnlyTheActorSeesTheReason() throws Exception {
        var owner = fixture();
        var incident = incident(owner);
        sample(owner, 84, true, -8, -6);
        var proposal = propose(incident, SCRIPT + HIGH_SUFFIX);
        var task = proposal.admission().confirmationTaskId();
        var peer = fixture().actor();
        for (String path : List.of("/approvals", "/approvals?includeDescendants=true")) {
            assertThat(approvalRows(peer, incident, path)).isEmpty();
        }
        assertThat(approve(peer, proposal.admission(), ALWAYS).statusCode()).isEqualTo(403);
        assertThat(jdbc.update("UPDATE task SET risk_level='LOW' WHERE id=?", task)).isOne();
        try {
            var mismatch = pending(incident);
            assertThat(mismatch.canConfirm()).isFalse();
            assertThat(mismatch.eligible()).isFalse();
            assertThat(mismatch.repairReuseBlock()).isNull();
            assertThat(mismatch.repairEvidence()).isNull();
            assertThatThrownBy(() -> approvals.confirm(task, owner.actor().getId()))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(449));
            assertStillPending(incident, proposal);
        } finally {
            jdbc.update("UPDATE task SET risk_level='HIGH' WHERE id=?", task);
        }
        assertThat(json.valueToTree(approvals.summary(task)).has("intent")).isFalse();
        org.mockito.Mockito.clearInvocations(risks);
        assertBlocked(incident, proposal, RepairReuseBlock.RISK_NOT_REUSABLE);
        org.mockito.Mockito.verifyNoInteractions(risks);
        assertThat(approve(owner.actor(), proposal.admission(), ONCE).statusCode()).isEqualTo(200);
        Job job = sent.poll(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(job).isNotNull();
        assertThat(verifyReceipt(incident, job).authorizations()).isEmpty();

        org.mockito.Mockito.clearInvocations(scopeOwner, risks);
        var history = approvalRows(owner.actor(), incident, "/approval-history");
        assertThat(history).hasSize(1);
        var receipt = history.required(0);
        assertThat(receipt.required("taskId").asText()).isEqualTo(task);
        assertThat(receipt.required("riskLevel").asText()).isEqualTo("HIGH");
        assertThat(receipt.required("repairReuseBlock").asText()).isEqualTo("RISK_NOT_REUSABLE");
        assertThat(receipt.toString()).doesNotContain("eligible", "repairEvidence", "script", "ops-repair-fixture");
        assertThat(approvalRows(peer, incident, "/approval-history")).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(scopeOwner, risks);
    }

    private PendingApprovalVO pending(Incident incident) {
        var binding = incident.binding();
        return executions.getPendingApprovalsForSession(binding.sessionId(), binding.actorId()).get(0);
    }

    private void assertBlocked(Incident incident, Proposal proposal, RepairReuseBlock block) throws Exception {
        var actor = incident.fixture().actor();
        var view = approvalRows(actor, incident, "/approvals").required(0);
        assertThat(view.required("id").asText()).isEqualTo(proposal.admission().confirmationTaskId());
        assertThat(view.required("canConfirm").asBoolean()).isEqualTo(block != RepairReuseBlock.SCOPE_CHANGED);
        assertThat(view.required("eligible").asBoolean()).isFalse();
        assertThat(view.required("repairReuseBlock").asText()).isEqualTo(block.name());
        var denied = approve(actor, proposal.admission(), ALWAYS);
        assertThat(denied.statusCode()).isEqualTo(409);
        assertThat(json.readTree(denied.body()).required("errorCode").asText()).isEqualTo(block.name());
        assertStillPending(incident, proposal);
    }

    private void assertStillPending(Incident incident, Proposal proposal) {
        assertThat(state(proposal)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_repair_authorization WHERE originating_attempt_id=?",
                Integer.class, proposal.admission().attemptId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job WHERE agent_id=?",
                Integer.class, incident.binding().agentId())).isZero();
        assertThat(sent).isEmpty();
    }

    private Fixture fixture() {
        long id = IDS.incrementAndGet();
        var actor = new User();
        actor.setUsername("ops-repair-" + id);
        actor.setPassword("{noop}unused");
        actor.setRole("super_admin");
        actor.setStatus(1);
        users.saveAndFlush(actor);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES (?,0)", actor.getId());
        jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
        String agentId = "ag-ops-repair-" + id;
        var agent = new Agent();
        agent.setId(agentId);
        agent.setHostname(agentId);
        agent.setIp("127.0.0.1");
        agent.setOs("linux");
        agent.setStatus(1);
        agent.observeHeartbeat(Instant.now());
        agents.saveAndFlush(agent);
        identities.initializeExisting(List.of(agentId));
        long diagnosticProbeId = IDS.incrementAndGet();
        probe(actor, agentId, id, MonitorReadOnlyProbeScripts.DISK_ROOT_PERCENT);
        probe(actor, agentId, diagnosticProbeId, MonitorReadOnlyProbeScripts.INODE_ROOT_PERCENT);
        return new Fixture(actor, agentId, id, diagnosticProbeId);
    }

    private void probe(User actor, String agentId, long id, String collector) {
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,enabled,target,interval_seconds,timeout_seconds,next_run_at,
                    created_by,version,target_agent_id,target_generation,managed,script_content)
                VALUES (?,?,'SHELL',TRUE,?,60,10,?,?,1,?,1,TRUE,?)
                """, id, agentId, agentId, LocalDateTime.now().plusDays(1), actor.getId(), agentId,
                MonitorReadOnlyProbeScripts.script(collector));
    }

    private Incident incident(Fixture fixture) {
        long id = IDS.incrementAndGet();
        var session = new AiChatSession();
        session.setId("ops_incident_fixture_" + id);
        session.setTitle("AI Ops test " + id);
        session.setUserId(fixture.actor().getId());
        sessions.saveAndFlush(session);
        var binding = new AiOpsRepairScope.Binding(fixture.actor().getId(), session.getId(),
                fixture.probeId(), id, fixture.agentId(), 1);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,
                    agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES (?,?,?,1,1,?,?,?,1,'FIRING',?,'{}','{}','{}',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, id, binding.planId(), fixture.probeId(), binding.actorId(), fixture.agentId(), fixture.agentId(), session.getId());
        var start = new DispatchProvenance.Incident(binding.planId(), 1, id, "run-" + id);
        var qualification = new AiOpsRepairScope.Scope(start, "plan-v1", LocalDateTime.now().minusMinutes(1),
                fixture.probeId(), METRIC, Map.of(fixture.probeId(), 1L, fixture.diagnosticProbeId(), 1L), Set.of(88L));
        when(scopeOwner.resolve(eq(binding), anyBoolean())).thenReturn(Optional.of(qualification));
        var origin = new OpsStartOrigin(OpsStartOrigin.Kind.INCIDENT, null, null);
        var links = new ChatSessionLinks(new ChatSessionLinks.Operations(binding.planId(), 1L,
                binding.actorId(), id, start.firstRunId(), origin), null, false);
        var context = new AiToolContext(binding.actorId(), null, binding.sessionId(), new AiToolContext.Global());
        return new Incident(fixture, binding, context.withLinks(links));
    }

    private void sample(Fixture fixture, double value, boolean trusted, int startOffset, int endOffset) {
        sample(fixture.probeId(), value, trusted, startOffset, endOffset);
        sample(fixture.diagnosticProbeId(), 94, trusted, startOffset, endOffset);
    }

    private void sample(long probeId, double value, boolean trusted, int startOffset, int endOffset) {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
        long run = IDS.incrementAndGet();
        jdbc.update("""
                INSERT INTO monitor_probe_run(id,probe_id,probe_version,status,started_at,finished_at,trusted)
                VALUES (?,?,1,'HEALTHY',?,?,?)
                """, run, probeId, now.plusSeconds(startOffset), now.plusSeconds(endOffset), trusted);
        jdbc.update("""
                INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit,recorded_at)
                VALUES (?,?,?,?,'%',?)
                """, probeId, run, METRIC, value, now.plusSeconds(endOffset));
    }

    private Proposal propose(Incident incident) throws Exception {
        return propose(incident, SCRIPT);
    }

    private Proposal propose(Incident incident, String script) throws Exception {
        var binding = incident.binding();
        String input = json.writeValueAsString(Map.of("title", "Repair fixture", "cause", "Measured threshold exceeded",
                "scriptContent", script, "parameters", Map.of("marker", "ops-repair-fixture"),
                "before", List.of(new AiOpsRepairEvidence.Condition(binding.planId(), METRIC, AiOpsRepairEvidence.Operator.GT, 80),
                        new AiOpsRepairEvidence.Condition(incident.fixture().diagnosticProbeId(), METRIC,
                                AiOpsRepairEvidence.Operator.GT, 90)),
                "after", List.of(new AiOpsRepairEvidence.Condition(binding.planId(), METRIC, AiOpsRepairEvidence.Operator.LT, 70))));
        var bound = Arrays.stream(tools.callbacks(incident.context(), binding.planId(), binding.incidentId(), binding.agentId(), binding.generation()))
                .filter(callback -> "proposeOpsRepair".equals(callback.getToolDefinition().name())).findFirst().orElseThrow();
        String invocation = UUID.randomUUID().toString();
        String run = UUID.randomUUID().toString();
        invocations.recordCall(incident.context(), run, invocation, "proposeOpsRepair", input);
        String output = ServerToolInvocation.call(invocation, incident.context(), "proposeOpsRepair", () -> bound.call(input));
        return new Proposal(json.readValue(output, AiOpsRepairService.Admission.class), invocation, run);
    }

    private JsonNode readTool(Incident incident, String name) throws Exception {
        var binding = incident.binding();
        var callback = Arrays.stream(tools.callbacks(incident.context(), binding.planId(), binding.incidentId(),
                        binding.agentId(), binding.generation()))
                .filter(tool -> name.equals(tool.getToolDefinition().name())).findFirst().orElseThrow();
        String output = ServerToolInvocation.call(UUID.randomUUID().toString(), incident.context(), name,
                () -> callback.call("{}"));
        assertThat(output).doesNotContain("authorization", "releaseBasis", "REUSE_AUTHORIZATION", "approvalStatus");
        return json.readTree(output);
    }

    private AiOpsRepairService.Admission reuseTool(Incident incident, String key, long id) throws Exception {
        var captured = captureReuse(incident, key, id);
        if (captured.failure() != null) throw captured.failure();
        assertThat(captured.value()).doesNotContain("authorization", "releaseBasis");
        return json.readValue(captured.value(), AiOpsRepairService.Admission.class);
    }

    private ServerToolInvocation.Captured<String> captureReuse(Incident incident, String key, long id) throws Exception {
        var binding = incident.binding();
        var callback = Arrays.stream(tools.callbacks(incident.context(), binding.planId(), binding.incidentId(),
                        binding.agentId(), binding.generation()))
                .filter(tool -> "reuseOpsRepair".equals(tool.getToolDefinition().name())).findFirst().orElseThrow();
        assertThat(callback.getToolDefinition().inputSchema()).contains("experienceId").doesNotContain("authorizationId");
        String invocation = UUID.randomUUID().toString();
        String input = json.writeValueAsString(Map.of(key, id));
        invocations.recordCall(incident.context(), UUID.randomUUID().toString(), invocation, "reuseOpsRepair", input);
        return ServerToolInvocation.capture(invocation, incident.context(), "reuseOpsRepair", () -> callback.call(input));
    }

    private AiOpsRepairService.Admission reuse(Incident incident, long id) {
        return repairs.reuse(incident.context(), incident.binding(), UUID.randomUUID().toString(), id);
    }

    private String state(Proposal proposal) {
        return jdbc.queryForObject("SELECT state FROM ai_ops_repair_attempt WHERE id=?", String.class, proposal.admission().attemptId());
    }

    private HttpResponse<String> get(User actor, String path) throws Exception {
        return getAi(actor, "/ops" + path);
    }

    private HttpResponse<String> getAi(User actor, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/ai" + path))
                .timeout(WAIT).header("Authorization", "Bearer " + jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L));
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode approvalRows(User actor, Incident incident, String path) throws Exception {
        var response = getAi(actor, "/chat/sessions/" + incident.binding().sessionId() + path);
        assertThat(response.statusCode()).isEqualTo(200);
        var rows = json.readTree(response.body()).required("data");
        assertThat(rows.isArray()).isTrue();
        return rows;
    }

    private HttpResponse<String> approve(User actor, AiOpsRepairService.Admission admission,
                                         AiOpsRepairService.Decision decision) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                        + "/api/v1/ai/chat/approve/" + admission.confirmationTaskId()))
                .timeout(WAIT).header("Authorization", "Bearer " + jwt.generateAccessToken(actor.getId(), actor.getUsername(), 0L));
        request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("decision", decision))));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JobResultRequest receipt(Job job, int exitCode) {
        var result = new JobResultRequest();
        result.setJobId(job.getId());
        result.setStatus(2);
        result.setExitCode(exitCode);
        result.setOutput("fixture");
        return result;
    }

    private record Fixture(User actor, String agentId, long probeId, long diagnosticProbeId) {}
    private record Incident(Fixture fixture, AiOpsRepairScope.Binding binding, AiToolContext context) {}
    private record Proposal(AiOpsRepairService.Admission admission, String invocation, String run) {
        String status() { return admission.status(); }
    }
}
