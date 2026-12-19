package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.model.vo.RiskAssessment;
import com.easyshell.server.ai.risk.CommandRiskEngine;
import com.easyshell.server.ai.risk.RiskLevel;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TaskCreateRequest;
import com.easyshell.server.model.dto.TaskTargetSnapshot;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.model.vo.TaskDetailVO;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeEvidenceVerifier;
import com.easyshell.server.repository.DispatchConfirmationRepository;
import com.easyshell.server.repository.TaskRepository;
import com.easyshell.server.repository.TaskTargetSnapshotRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchConfirmationHmac;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CollectorApprovalProjectionTest {
    private int reads;
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "") {
        @Override public Connection getConnection() throws SQLException {
            reads++;
            return super.getConnection();
        }
    });
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AiOpsStore store = new AiOpsStore(jdbc, json);
    private final DispatchConfirmationRepository rows = mock(DispatchConfirmationRepository.class);
    private final DispatchConfirmationHmac signatures = new DispatchConfirmationHmac(Base64.getEncoder().encodeToString(new byte[32]));
    private final AiOpsTargets targets = mock(AiOpsTargets.class);
    private final CommandRiskEngine risks = mock(CommandRiskEngine.class);
    private final AiOpsCollectorApprovals approvals = new AiOpsCollectorApprovals(store, targets, risks, signatures, rows, null, null);
    private final DispatchConfirmationService service = new DispatchConfirmationService(rows, null, null, null, null,
            null, null, null, null, null, null, null, json, null, signatures, null, null);

    CollectorApprovalProjectionTest() {
        ReflectionTestUtils.setField(service, "collectorApprovals", approvals);
        when(targets.generations(any(), eq(41L))).thenReturn(Map.of("host", 7L));
        when(risks.assessScript(anyString())).thenReturn(RiskAssessment.of(RiskLevel.HIGH, List.of()));
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(19,41,1,'ops','{"enabled":true,"targetType":"agent","targetIds":["host"]}',TRUE)
                """);
    }

    @Test void bindsSameNamedRulesByTaskWithOneBatchReadAndIsolatesBrokenConsents() {
        var first = pending(1, 15);
        var second = pending(2, 60);
        var broken = pending(3, 5);
        var missing = pending(4, 10);
        var ids = List.of("task-1", "task-2", "task-3", "task-4");
        when(rows.findByPendingTaskIdIn(ids)).thenReturn(List.of(second, missing, first, broken));
        jdbc.update("UPDATE ai_ops_collector_consent SET probes_json='bad' WHERE rule_id=3");
        jdbc.update("DELETE FROM ai_ops_collector_consent WHERE rule_id=4");
        reads = 0;
        var batch = service.summaries(ids);
        assertThat(reads).isOne();
        verify(rows).findByPendingTaskIdIn(ids);
        verifyNoMoreInteractions(rows);
        assertThat(batch.get("task-1").collector()).isEqualTo(new TaskDetailVO.Collector("Disk", 15));
        assertThat(batch.get("task-2").collector()).isEqualTo(new TaskDetailVO.Collector("Disk", 60));
        assertThat(batch.get("task-1").confirmable()).isTrue();
        assertThat(batch.get("task-1").source()).isEqualTo(AiOpsCollectorApprovals.SOURCE);
        assertThat(batch.get("task-1")).isEqualTo(service.summary("task-1"));
        unavailable(batch.get("task-3"));
        unavailable(batch.get("task-4"));
    }

    @Test void failsClosedForRuleDriftActorMismatchTaskMismatchGenerationAndSignature() {
        var approval = pending(1, 15);
        var original = jdbc.queryForObject("SELECT definition_json FROM ai_ops_rule WHERE id=1", String.class);
        jdbc.update("UPDATE ai_ops_rule SET definition_json=? WHERE id=1", store.json(definition(60)));
        unavailable(service.summary("task-1"));
        jdbc.update("UPDATE ai_ops_rule SET definition_json=? WHERE id=1", original);
        jdbc.update("UPDATE ai_ops_plan SET actor_id=42");
        unavailable(service.summary("task-1"));
        jdbc.update("UPDATE ai_ops_plan SET actor_id=41");
        jdbc.update("UPDATE task SET source='ai_auto' WHERE id='task-1'");
        unavailable(service.summary("task-1"));
        jdbc.update("UPDATE task SET source=? WHERE id='task-1'", AiOpsCollectorApprovals.SOURCE);
        assertThat(service.summary("task-1").confirmable()).isTrue();
        String originalScope = approval.getTargetsJson();
        approval.setTargetsJson(store.json(scope(1, 15, 8)));
        approval.setIntentHmac(signatures.sign(approval));
        unavailable(service.summary("task-1"));
        approval.setTargetsJson(originalScope);
        unavailable(service.summary("task-1"));
        assertThat(service.summary("task-1").source()).isNull();
    }

    @Test void sameScriptAndHostCannotTransferConsentBetweenIntervalsOrRuleIdentities() {
        var first = pending(1, 15);
        var second = pending(2, 60);
        assertThat(first.getFinalScript()).isEqualTo(second.getFinalScript());
        assertThat(service.summary("task-1").targets()).isEqualTo(service.summary("task-2").targets());
        assertThat(approvals.confirm(first, 41)).isEqualTo(1L);
        assertThat(approvals.confirm(second, 41)).isEqualTo(2L);
        jdbc.update("UPDATE ai_ops_collector_consent SET pending_task_id='moving' WHERE rule_id=1");
        jdbc.update("UPDATE ai_ops_collector_consent SET pending_task_id='task-1' WHERE rule_id=2");
        jdbc.update("UPDATE ai_ops_collector_consent SET pending_task_id='task-2' WHERE rule_id=1");
        var ids = List.of("task-1", "task-2");
        when(rows.findByPendingTaskIdIn(ids)).thenReturn(List.of(first, second));
        assertThat(service.summaries(ids)).hasSize(2).allSatisfy((id, view) -> unavailable(view));
        denied(first);
        denied(second);
    }

    @Test void rewritingBothDefinitionAndStoredFingerprintCannotChangeTheSignedInterval() {
        var first = pending(1, 15);
        jdbc.update("UPDATE ai_ops_rule SET definition_json=? WHERE id=1", store.json(definition(60)));
        jdbc.update("UPDATE ai_ops_collector_consent SET rule_fingerprint=? WHERE rule_id=1", scope(1, 60, 7).fingerprint());
        denied(first);
        var wrongRule = new AiOpsCollectorApprovals.Scope(19, 1, 2, scope(1, 60, 7).fingerprint(), scope(1, 60, 7).probes());
        first.setTargetsJson(store.json(wrongRule));
        first.setIntentHmac(signatures.sign(first));
        denied(first);
    }

    @Test void signedCollectorCannotRunWithChangedProbeIntervalOrTimeout() {
        var approval = pending(1, 15);
        approval.setStatus("approved");
        approval.setDecidedBy(41L);
        approval.setDecidedAt(LocalDateTime.now());
        approval.setApprovedCollectorRuleId(1L);
        when(targets.current(any(), eq(41L), eq("host"), eq(7L))).thenReturn(true);
        jdbc.update("""
                INSERT INTO monitor_probe(id,name,kind,target,target_agent_id,target_generation,script_content,
                        interval_seconds,timeout_seconds,created_by,managed)
                VALUES(1,'probe','SHELL','host','host',7,?,15,10,41,TRUE)
                """, approval.getFinalScript());
        var probe = new MonitorProbe();
        probe.setId(1L);
        probe.setCreatedBy(41L);
        probe.setTargetAgentId("host");
        probe.setTargetGeneration(7L);
        probe.setScriptContent(approval.getFinalScript());
        probe.setIntervalSeconds(15);
        probe.setTimeoutSeconds(10);
        assertThat(approvals.permits(probe, RiskLevel.HIGH)).isTrue();
        probe.setIntervalSeconds(5);
        assertThat(approvals.permits(probe, RiskLevel.HIGH)).isFalse();
        probe.setIntervalSeconds(15);
        probe.setTimeoutSeconds(30);
        assertThat(approvals.permits(probe, RiskLevel.HIGH)).isFalse();
        probe.setTimeoutSeconds(10);
        assertThat(approvals.permits(probe, RiskLevel.HIGH)).isTrue();
    }

    @Test void legacyHostOnlySignaturesNeverAuthorizeConfirmationTrialOrRecurringUse() {
        var approval = pending(1, 15);
        approval.setTargetsJson(store.json(List.of(new TaskTargetSnapshot.Target("host", 7))));
        approval.setIntentHmac(signatures.sign(approval));
        denied(approval);
        var plan = store.plan(19, false);
        var rule = store.rule(19, 1);
        assertThat(approvals.needsNewRequest(plan, rule)).isTrue();
        approval.setStatus("approved");
        approval.setDecidedBy(41L);
        approval.setDecidedAt(LocalDateTime.now());
        approval.setApprovedCollectorRuleId(1L);
        assertThat(approvals.approved(approvals.consent(1), rule, 41)).isNull();
        assertThat(approvals.needsApprovalBeforeTrial(plan, rule)).isTrue();
        assertThat(approvals.currentAuthorization(plan, rule, approval.getFinalScript(), approvals.consent(1).probes(),
                true, LocalDateTime.now()).permitsTrial()).isFalse();
    }

    @Test void standaloneSubmissionSignsOnlyTheExactCollectorScopeAndPreservesOrdinaryTargets() {
        var users = mock(LiteUserAccess.class);
        var actor = new User();
        actor.setUsername("owner");
        when(users.requireActive(41L)).thenReturn(actor);
        var identities = mock(HostIdentityService.class);
        when(identities.lock("host")).thenReturn(new HostIdentityService.Identity("host", 7, true));
        var hosts = mock(HostAclService.class);
        when(hosts.isActiveGeneration(41L, "host", 7)).thenReturn(true);
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0));
        var submit = new DispatchConfirmationService(rows, mock(TaskRepository.class), mock(TaskTargetSnapshotRepository.class),
                null, identities, hosts, null, null, risks, filter, users, mock(AuditLogService.class), json,
                null, signatures, null, null);
        var request = new TaskCreateRequest();
        request.setName("Disk");
        request.setScriptContent(AiOpsCollectors.script(definition(15)));
        request.setTimeoutSeconds(10);
        request.setAgentIds(List.of("host"));
        var scope = scope(1, 15, 7);
        assertThatThrownBy(() -> submit.submitCollector(request, 41, null, scope(1, 15, 8))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> submit.submit(request, 41L, AiOpsCollectorApprovals.SOURCE, null)).isInstanceOf(BusinessException.class);
        var task = submit.submitCollector(request, 41, null, scope);
        submit.submit(request, 41L, "manual", null);
        var saved = ArgumentCaptor.forClass(DispatchConfirmation.class);
        verify(rows, times(2)).save(saved.capture());
        var collector = saved.getAllValues().get(0);
        assertThat(collector.getPendingTaskId()).isEqualTo(task.getId());
        assertThat(signatures.valid(collector)).isTrue();
        assertThat(store.read(collector.getTargetsJson(), AiOpsCollectorApprovals.Scope.class)).isEqualTo(scope);
        collector.setTargetsJson(store.json(scope(1, 60, 7)));
        assertThat(signatures.valid(collector)).isFalse();
        var ordinary = saved.getAllValues().get(1);
        assertThat(signatures.valid(ordinary)).isTrue();
        assertThat(ordinary.getTargetsJson()).isEqualTo(store.json(scope.targets()));
    }

    private void denied(DispatchConfirmation approval) {
        assertThat(signatures.valid(approval)).isTrue();
        unavailable(service.summary(approval.getPendingTaskId()));
        assertThatThrownBy(() -> approvals.confirm(approval, 41)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(409));
    }

    private static void unavailable(TaskDetailVO.Confirmation confirmation) {
        assertThat(confirmation.confirmable()).isFalse();
        assertThat(confirmation.collector()).isNull();
    }

    private static AiOpsModels.RuleInput definition(int interval) {
        return new AiOpsModels.RuleInput("Disk", "CUSTOM_SHELL", "GT", 90., interval, 10, false, null,
                "host", null, "printf 5", null);
    }

    private AiOpsCollectorApprovals.Scope scope(long ruleId, int interval, long generation) {
        return new AiOpsCollectorApprovals.Scope(19, 1, ruleId, MonitorProbeEvidenceVerifier.sha256(store.json(definition(interval))),
                List.of(new AiOpsCollectorApprovals.ProbeGrant(ruleId, "host", generation)));
    }

    private DispatchConfirmation pending(long ruleId, int interval) {
        String task = "task-" + ruleId;
        String definition = store.json(definition(interval));
        String script = AiOpsCollectors.script(definition(interval));
        jdbc.update("""
                INSERT INTO ai_ops_rule(id,plan_id,version,probe_revision,definition_json,enabled,locked,deleted)
                VALUES(?,19,1,1,?,FALSE,FALSE,FALSE)
                """, ruleId, definition);
        jdbc.update("""
                INSERT INTO ai_ops_rule_instance(rule_id,plan_id,agent_id,generation,probe_id,rule_version,status)
                VALUES(?,19,'host',7,?,1,'PAUSED')
                """, ruleId, ruleId);
        jdbc.update("""
                INSERT INTO task(id,name,status,timeout_seconds,created_by,source,approval_status,script_type,script_content,risk_level)
                VALUES(?,'[AI Ops recurring collection / Every 200s] Fake',6,10,41,?,'pending','shell',?,'HIGH')
                """, task, AiOpsCollectorApprovals.SOURCE, script);
        jdbc.update("""
                INSERT INTO ai_ops_collector_consent(rule_id,plan_id,plan_version,pending_task_id,rule_fingerprint,probes_json)
                VALUES(?,19,1,?,?,?)
                """, ruleId, task, MonitorProbeEvidenceVerifier.sha256(definition),
                store.json(List.of(new AiOpsCollectorApprovals.ProbeGrant(ruleId, "host", 7))));
        var approval = new DispatchConfirmation();
        approval.setId("approval-" + ruleId);
        approval.setPendingTaskId(task);
        approval.setSource(AiOpsCollectorApprovals.SOURCE);
        approval.setSubmittedBy(41L);
        approval.setSubmittedUsername("owner");
        approval.setCreatedAt(LocalDateTime.now());
        approval.setExpiresAt(approval.getCreatedAt().plusMinutes(15));
        approval.setStatus("pending");
        approval.setScriptType("shell");
        approval.setFinalScript(script);
        approval.setScriptPreview(script);
        approval.setRiskLevel("HIGH");
        approval.setTimeoutSeconds(10);
        approval.setTargetsJson(store.json(scope(ruleId, interval, 7)));
        approval.setIntentHmac(signatures.sign(approval));
        when(rows.findByPendingTaskId(task)).thenReturn(Optional.of(approval));
        return approval;
    }
}
