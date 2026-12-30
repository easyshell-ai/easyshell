package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.service.ChatContinuationWaitingEvent;
import com.easyshell.server.ai.service.ChatRunEndedEvent;
import com.easyshell.server.ai.service.ChatTurnService;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.model.entity.DispatchConfirmation;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AiOpsFollowUpApprovalTest {
    private static final long OWNER = 1L;
    private final DriverManagerDataSource data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(data);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(data));
    private final AiOpsStore store = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules());
    private final DispatchConfirmationService confirmations = mock(DispatchConfirmationService.class);
    private final AiOpsAutoApproval approvals;

    AiOpsFollowUpApprovalTest() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("confirmations", confirmations);
        approvals = new AiOpsAutoApproval(store, beans.getBeanProvider(DispatchConfirmationService.class));
    }

    @Test
    void reopeningOnePlanAfterRestartOnlyAppliesToItsOwnPendingDecisions() {
        long p = insertPlan(List.of("LOW"));
        long q = insertPlan(List.of());
        var setup = waitFor(p, "setup-p", null).collector("collector-p", 1);
        var other = waitFor(q, "setup-q", null).collector("collector-q", 2);
        var first = waitFor(p, "incident-one", 1L).repair("repair-one");
        var second = waitFor(p, "incident-two", 2L).repair("repair-two");
        var otherRepair = waitFor(q, "incident-q", 3L).repair("repair-q");
        tx.executeWithoutResult(status -> {
            assertThat(approvals.allows(setup, DispatchSource.chatSession("setup-p", null))).isTrue();
            assertThat(approvals.allows(first, DispatchSource.chatSession("incident-one", null))).isTrue();
            assertThat(approvals.allows(second, DispatchSource.chatSession("incident-two", null))).isTrue();
            assertThat(approvals.allows(other, DispatchSource.chatSession("setup-q", null))).isFalse();
            assertThat(approvals.allows(otherRepair, DispatchSource.chatSession("incident-q", null))).isFalse();
        });
        String change = "UPDATE ai_ops_plan SET definition_json=?,approval_revision=approval_revision+1 WHERE id=?";
        assertThat(jdbc.update(change, definition(List.of()), p)).isOne();
        tx.executeWithoutResult(status -> assertThat(approvals.allows(second,
                DispatchSource.chatSession("incident-two", null))).isFalse());
        approvals.reconcile();
        verifyNoInteractions(confirmations);
        assertThat(jdbc.update(change, definition(List.of("LOW")), p)).isOne();
        var beans = new StaticListableBeanFactory();
        beans.addBean("confirmations", confirmations);
        var restarted = new AiOpsAutoApproval(new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules()),
                beans.getBeanProvider(DispatchConfirmationService.class));
        restarted.reconcile();
        verify(confirmations).confirmForOpsPlan("collector-p", OWNER);
        verify(confirmations).confirmForOpsPlan("repair-one", OWNER);
        verify(confirmations).confirmForOpsPlan("repair-two", OWNER);
        verifyNoMoreInteractions(confirmations);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job", Integer.class)).isZero();
    }

    private long insertPlan(List<String> levels) {
        return store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled) VALUES(?,1,'Watch',?,TRUE)
                """, OWNER, definition(levels));
    }

    private OpsApprovalWait waitFor(long plan, String session, Long probe) {
        Long incidentId = probe == null ? null : store.insert("""
                INSERT INTO ai_ops_incident(plan_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,generation,
                    status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(?,?,1,1,?,'host','host',1,'FIRING',?,'{}','{}','{}',CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))
                """, plan, probe, OWNER, session);
        var row = store.plan(plan, false);
        store.queue(row, incidentId, session, probe == null ? OpsStartOrigin.automatic(row) : OpsStartOrigin.incident());
        return new OpsApprovalWait(store, session);
    }

    @Test
    void ownerCanWaitTwiceOnALaterTurnAfterAResumedStartup() {
        var waits = completedStartup(false, true);
        var source = DispatchSource.chatSession(waits.session(), null);
        var first = waits.collector("first", 2);
        tx.executeWithoutResult(s -> assertThat(approvals.allows(first, source)).isTrue());
        var second = waits.collector("second", 3);
        tx.executeWithoutResult(s -> {
            assertThat(approvals.allows(first, source)).isFalse();
            assertThat(approvals.allows(second, source)).isTrue();
            var other = new TransactionTemplate(tx.getTransactionManager());
            other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            other.executeWithoutResult(writer -> {
                for (String table : List.of("ai_chat_session", "ai_chat_turn", "ai_chat_run_attempt", "ai_chat_run_snapshot")) {
                    assertThat(jdbc.queryForList("SELECT 1 FROM " + table + " FOR UPDATE SKIP LOCKED", Integer.class))
                            .as(table).isEmpty();
                }
            });
        });
        assertThat(store.start(waits.session()).orElseThrow().runId()).isEqualTo("run-setup");
        assertThat(store.startView(waits.session()).orElseThrow().runId()).isEqualTo("setup-complete");
        approvals.waiting(new ChatContinuationWaitingEvent(waits.session(), 99L, "RISK_CONFIRMATION", "second"));
        verifyNoInteractions(confirmations);
        // Synchronous notification can beat the final snapshot and WAITING_APPROVAL projection.
        tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            jdbc.update("UPDATE ai_chat_turn SET status='RUNNING',approval_task_id=NULL WHERE id='follow-up'");
            jdbc.update("UPDATE ai_chat_run_attempt SET status='RUNNING' WHERE run_id='run-second'");
            jdbc.update("UPDATE ai_chat_run_snapshot SET status='RUNNING',finished=FALSE WHERE run_id='run-second'");
            assertThat(approvals.allows(second, source)).isTrue();
            approvals.waiting(new ChatContinuationWaitingEvent(waits.session(), OWNER, "RISK_CONFIRMATION", "second"));
        });
        verify(confirmations).confirmForOpsPlan("second", OWNER);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?,approval_revision=approval_revision+1", definition(List.of()));
        tx.executeWithoutResult(s -> assertThat(approvals.allows(second, source)).isFalse());
        approvals.reconcile();
        verifyNoMoreInteractions(confirmations);
    }

    private enum Mismatch {
        FUTURE, VERSION, MODE, INVOCATION, CALL_ID, TOOL, DUPLICATE, FIRST_RUN, READ_ONLY, TRANSCRIPT, SCOPE
    }

    @ParameterizedTest
    @EnumSource(Mismatch.class)
    void automaticDecisionNeedsTheExactFrozenCall(Mismatch mismatch) {
        var waits = completedStartup(false, true);
        var request = waits.collector("pending", 2);
        var source = DispatchSource.chatSession(waits.session(), null);
        tx.executeWithoutResult(s -> assertThat(approvals.allows(request, source)).isTrue());
        var payload = store.read(jdbc.queryForObject(
                "SELECT payload_json FROM ai_chat_continuation WHERE wait_ref='pending'", String.class), ObjectNode.class);
        var calls = payload.withArray("turnToolCalls");
        var state = (ObjectNode) payload.at("/repeatedGuard/turnState");
        int version = payload.required("payloadVersion").asInt();
        switch (mismatch) {
            case FUTURE -> version = 99;
            case VERSION -> payload.put("payloadVersion", 1);
            case MODE -> payload.put("executionMode", "PLAN");
            case INVOCATION -> payload.put("pendingInvocationId", "inv-setup");
            case CALL_ID -> payload.put("pendingToolCallId", "another-call");
            case TOOL -> ((ObjectNode) calls.get(0)).put("name", "updateOpsRule");
            case DUPLICATE -> {
                calls.add(calls.get(0).deepCopy());
                ((ObjectNode) payload.at("/messages/0")).set("toolCalls", calls.deepCopy());
            }
            case SCOPE -> ((ObjectNode) payload.get("scope")).put("kind", "UNKNOWN");
            case FIRST_RUN -> ((ObjectNode) state.at("/links/operations")).put("firstRunId", "run-pending");
            case READ_ONLY -> state.put("reviewOnly", true);
            case TRANSCRIPT -> payload.putArray("messages");
        }
        assertThat(jdbc.update("""
                UPDATE ai_chat_continuation SET payload_version=?,payload_json=? WHERE wait_ref='pending'
                """, version, store.json(payload))).isOne();
        tx.executeWithoutResult(s -> assertThat(approvals.allows(request, source)).isFalse());
        approvals.waiting(new ChatContinuationWaitingEvent(waits.session(), OWNER, "RISK_CONFIRMATION", "pending"));
        approvals.reconcile();
        verifyNoInteractions(confirmations);
    }

    @Test
    void completedStatusAloneCannotAuthorizeAnUnrelatedOrSupersededWait() {
        var waits = completedStartup(false, true);
        waits.collector("first", 2);
        var second = waits.collector("second", 3);
        rejectChanges(waits, second, List.of(
                "UPDATE ai_ops_start SET status='WAITING'",
                "UPDATE ai_ops_start SET run_id='setup-complete'",
                "UPDATE ai_ops_start SET run_id='run-first',status='WAITING'",
                "UPDATE ai_ops_plan SET version=version+1",
                "UPDATE ai_ops_plan SET wake_version=wake_version+1",
                "UPDATE ai_ops_start SET trigger_kind=NULL,requested_by=NULL,wake_version=NULL",
                "UPDATE ai_ops_start SET trigger_kind='MANUAL_RUN'",
                "UPDATE ai_ops_start SET requested_by=99",
                "UPDATE ai_ops_start SET wake_version=NULL",
                "UPDATE ai_chat_session SET user_id=99",
                "UPDATE ai_chat_session SET archived_at=CURRENT_TIMESTAMP(6)",
                "UPDATE ai_chat_session SET review_incident_ref='ops:123'",
                "UPDATE ai_chat_turn SET user_id=99 WHERE status='COMPLETED'",
                "UPDATE ai_chat_turn SET user_id=99 WHERE id='follow-up'",
                "UPDATE ai_chat_turn SET status='FAILED' WHERE status='COMPLETED'",
                "UPDATE ai_chat_turn SET active_run_id='setup-complete' WHERE status='COMPLETED'",
                "UPDATE ai_chat_run_attempt SET status='FAILED' WHERE run_id='run-setup'",
                "UPDATE ai_chat_run_attempt SET turn_id='unrelated' WHERE run_id='setup-complete'",
                "UPDATE ai_chat_run_attempt SET finished_at=NULL WHERE run_id='setup-complete'",
                "UPDATE ai_chat_run_snapshot SET status='INTERRUPTED' WHERE run_id='setup-complete'",
                "UPDATE ai_chat_run_snapshot SET session_id='foreign' WHERE run_id='run-setup'",
                "UPDATE ai_chat_run_attempt SET status='CANCELLED' WHERE run_id='run-first'",
                "UPDATE ai_chat_shell_invocation SET origin_run_id='run-setup' WHERE approval_task_id='second'",
                "UPDATE ai_chat_continuation SET user_id=99 WHERE wait_ref='second'",
                "UPDATE ai_ops_collector_consent SET completed=TRUE WHERE pending_task_id='second'",
                "INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)"
                        + " SELECT 'later',id,session_id,3,'RUNNING' FROM ai_chat_turn WHERE status='COMPLETED'",
                "INSERT INTO ai_chat_run_attempt(run_id,turn_id,session_id,attempt_no,status)"
                        + " SELECT 'later',id,session_id,3,'RUNNING' FROM ai_chat_turn WHERE id='follow-up'",
                "INSERT INTO ai_chat_turn(id,session_id,user_id,status,finished_at)"
                        + " SELECT 'later',session_id,user_id,'COMPLETED',CURRENT_TIMESTAMP(6) FROM ai_chat_turn WHERE id='follow-up'",
                "INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,status)"
                        + " SELECT 'ops_config_later',plan_id,plan_version,actor_id,'PENDING' FROM ai_ops_start"));
    }

    @Test
    void incidentScriptsNeedTheExactIncidentHostAndRiskEvenWhenTheOwnerChangesPolicyDuringTheWait() {
        long plan = insertPlan(List.of("LOW"));
        var waits = waitFor(plan, "incident-script", 1L);
        var script = waits.script("diagnose", "MEDIUM");
        var source = DispatchSource.chatSession(waits.session(), null);
        tx.executeWithoutResult(s -> assertThat(approvals.allows(script, source)).isFalse());
        var legacy = store.read(definition(List.of("LOW", "MEDIUM")), AiOpsModels.PlanInput.class);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?", store.json(legacy.withApprovals(legacy.approvalLevels(), null)));
        approvals.reconcile();
        verifyNoInteractions(confirmations);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=?,approval_revision=approval_revision+1",
                definition(List.of("LOW", "MEDIUM")));
        rejectChanges(waits, script, List.of(
                "UPDATE ai_ops_incident SET status='RECOVERED'",
                "UPDATE ai_ops_incident SET agent_id='other'",
                "UPDATE ai_ops_incident SET generation=2",
                "UPDATE ai_ops_plan SET wake_enabled=FALSE",
                "UPDATE ai_ops_plan SET version=version+1",
                "UPDATE dispatch_confirmation SET signature_version=1,provenance_json=NULL",
                "UPDATE dispatch_confirmation SET provenance_json='{}'",
                "UPDATE ai_chat_shell_invocation SET tool_name='proposeOpsRepair'"));
        approvals.reconcile();
        verify(confirmations).confirmForOpsPlan("diagnose", OWNER);
        waits.script("outside", "HIGH");
        approvals.reconcile();
        verifyNoMoreInteractions(confirmations);
    }

    @Test
    void laterRepairStillNeedsTheSameOwnerFiringIncidentAndCurrentWake() {
        var waits = completedStartup(true, false);
        var repair = waits.repair("repair");
        rejectChanges(waits, repair, List.of(
                "UPDATE ai_ops_incident SET status='RECOVERED'",
                "UPDATE ai_ops_incident SET actor_id=99",
                "UPDATE ai_ops_incident SET session_id='other'",
                "UPDATE ai_ops_plan SET wake_enabled=FALSE",
                "UPDATE ai_ops_plan SET wake_version=wake_version+1",
                "UPDATE ai_ops_repair_attempt SET invocation_id='inv-setup'"));
        approvals.reconcile();
        verify(confirmations).confirmForOpsPlan("repair", OWNER);
    }

    private void rejectChanges(OpsApprovalWait waits, DispatchConfirmation request, List<String> mutations) {
        var source = DispatchSource.chatSession(waits.session(), null);
        tx.executeWithoutResult(s -> assertThat(approvals.allows(request, source)).isTrue());
        for (String change : mutations) {
            tx.executeWithoutResult(s -> {
                s.setRollbackOnly();
                assertThat(jdbc.update(change)).as(change).isOne();
                assertThat(approvals.allows(request, source)).as(change).isFalse();
                approvals.reconcile();
            });
        }
        verifyNoInteractions(confirmations);
    }

    private String definition(List<String> levels) {
        return store.json(new AiOpsModels.PlanInput("Watch", "Observe", "agent", List.of("host"), List.of(),
                true, false, List.of(), null, null, null).withApprovals(levels));
    }

    private OpsApprovalWait completedStartup(boolean incident, boolean resume) {
        String session = incident ? "opaque-incident" : "opaque-configuration";
        var setup = waitFor(insertPlan(List.of("LOW")), session, incident ? 1L : null);
        if (resume) {
            setup.collector("setup", 1);
            jdbc.update("""
                    UPDATE ai_chat_continuation SET state='RESUMED',successor_run_id='setup-complete',resolved_at=CURRENT_TIMESTAMP(6)
                    WHERE wait_ref='setup'
                    """);
        } else {
            jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,'Ops',0)", session, OWNER);
            jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='setup-complete' WHERE session_id=?", session);
        }
        var turns = new ChatTurnService(jdbc, tx.getTransactionManager(), event -> {});
        turns.onRunStarted(session, OWNER, "setup-complete", null, null, !resume);
        new ChatRunRepository(jdbc).save(new ChatRunRepository.Row("setup-complete", session, "COMPLETED",
                1, 0, "", false, "[]", true, null));
        turns.onRunEnded(new ChatRunEndedEvent(session, "setup-complete", "COMPLETED", false, false));
        jdbc.update("UPDATE ai_ops_start SET status='COMPLETED' WHERE session_id=?", session);
        return new OpsApprovalWait(store, session, "follow-up");
    }
}
