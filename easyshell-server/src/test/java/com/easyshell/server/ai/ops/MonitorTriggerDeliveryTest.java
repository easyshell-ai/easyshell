package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.ops.repair.AiOpsRepairScope;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.DispatchSource;
import com.easyshell.server.monitor.service.MonitorObservation;
import com.easyshell.server.monitor.service.MonitorProbeExecutor.Metric;
import com.easyshell.server.monitor.service.MonitorRunCompleted;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorTriggerDeliveryTest {
    private final AiOpsTargets targets = mock(AiOpsTargets.class);
    private final ChannelMessageRouter channels = mock(ChannelMessageRouter.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final AiChatService chat = mock(AiChatService.class);
    private TransactionTemplate tx;
    private AiOpsStore store;
    private JdbcTemplate jdbc;
    private AiOpsIncidents incidents;
    private AiOpsIncidentContext context;
    private AiOpsSessionWorker worker;
    private MonitorTriggerDelivery delivery;
    private MonitorTriggerCommands commands;
    private MonitorTriggerEngine engine;
    private long plan;
    private long probe;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() {
        var data = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        store = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules());
        when(targets.actorActive(1L)).thenReturn(true);
        context = new AiOpsIncidentContext(store, targets);
        incidents = new AiOpsIncidents(store, targets, context, new AiOpsFaultGroups(store));
        ObjectProvider<AiChatService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(chat);
        worker = new AiOpsSessionWorker(store, targets, context, mock(AiOpsChatSessions.class),
                new ChatRunRepository(jdbc), models, provider, tx);
        commands = new MonitorTriggerCommands(store, targets);
        engine = new MonitorTriggerEngine(store, tx);
        delivery = new MonitorTriggerDelivery(store, targets, tx,
                new ChatNotificationService(jdbc, new SensitiveDataFilter()), channels);
        probe = store.insert("""
                INSERT INTO monitor_probe(name,kind,target,config_json,created_by,interval_seconds,timeout_seconds)
                VALUES('external','HTTP','example.test','{"url":"https://example.test/status"}',1,60,10)
                """);
        var input = new PlanInput("Check service", "Investigate", "agent", List.of("a"), List.of(),
                true, false, List.of(), null, null, null);
        plan = store.insert("""
                INSERT INTO ai_ops_plan(actor_id,version,name,definition_json,enabled) VALUES(1,1,'Check service',?,TRUE)
                """, store.json(input));
    }

    @Test
    void networkScopeIsRecheckedForAiSubscriptionsOnlyDuringDeliveryAndPlanEdits() {
        String endpoint = "https://example.test/status";
        var definition = new PlanInput("Check service", "Investigate", "agent", List.of("a"), List.of(),
                true, false, List.of(), null, null, List.of(), List.of(endpoint), false, List.of());
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=?", store.json(definition), plan);
        long ai = create("GTE", 500, List.of());
        long manual = create("EQ", 503, List.of());
        var sub = jdbc.queryForObject("SELECT * FROM monitor_subscription WHERE trigger_id=?",
                MonitorBindings::subscription, ai);
        jdbc.update("""
                INSERT INTO monitor_subscription_change(subscription_id,version,actor_id,action,snapshot_json)
                VALUES(?,?,1,'AI_SUBSCRIBE',?)
                """, sub.id(), sub.version(), store.json(Map.of("sessionId", "configuration", "probeId", probe,
                "probeVersion", 0, "planId", plan, "metric", sub.metric(), "bindingRevision", sub.binding(),
                "endpoint", endpoint)));
        var current = store.plan(plan, false);
        assertThat(MonitorAiBinding.allowed(store, current, sub, probe, 0)).isTrue();
        assertThat(MonitorAiBinding.allowed(store, current, sub, probe, 1)).isFalse();
        sample(503);
        engine.evaluate(probe);
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=?", store.json(
                new PlanInput("Check service", "Investigate", "agent", List.of("a"), List.of(),
                        true, false, List.of(), null, null, List.of(), List.of(endpoint + "/other"), false, List.of())), plan);
        delivery.sweep();
        assertThat(count("ai_ops_start")).isOne();
        assertThat(latest(manual).trigger().value()).isEqualTo(503);
        tx.executeWithoutResult(s -> new MonitorPlanBindings(store, targets).changed(store.plan(plan, true)));
        assertThat(jdbc.queryForList("SELECT trigger_id FROM monitor_subscription WHERE retired=TRUE", Long.class))
                .containsExactly(ai);
        assertThat(jdbc.queryForList("SELECT trigger_id FROM monitor_subscription WHERE retired=FALSE", Long.class))
                .containsExactly(manual);
    }

    @Test
    void orderedBacklogSurvivesRawTrimAndOnlyTheStillFiringConditionStarts() {
        long high = create("GTE", 500, List.of());
        long exact = create("EQ", 503, List.of());
        sample(503);
        sample(504);
        engine.evaluate(probe);
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", probe);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", probe);
        jdbc.update("UPDATE monitor_probe SET version=version+1 WHERE id=?", probe);
        jdbc.update("UPDATE monitor_trigger SET name='renamed',version=version+1 WHERE id=?", high);
        delivery.sweep();
        delivery.sweep();
        var first = latest(high);
        var cleared = latest(exact);
        assertThat(first.start().status()).isEqualTo("PENDING");
        assertThat(first.agentId()).isNull();
        assertThat(first.trigger().target()).isEqualTo("https://example.test/status");
        assertThat(cleared.status()).isEqualTo("RECOVERED");
        assertThat(cleared.trigger().value()).isEqualTo(503);
        assertThat(cleared.recovery().value()).isEqualTo(504);
        assertThat(cleared.start()).isNull();
        assertThat(incidents.detail(1L, cleared.id()).availableSessionIds()).isEmpty();
        assertThat(incidents.detail(1L, first.id()).availableSessionIds()).isEmpty();
        assertThat(count("ai_ops_start")).isOne();
        assertThat(count("monitor_delivery WHERE status='DONE'")).isEqualTo(3);
        assertThat(incidents.list(2L, plan, null, null, 10)).isEmpty();
        assertThatThrownBy(() -> incidents.detail(2L, first.id())).hasMessage("AI_OPS_INCIDENT_NOT_FOUND");
        store.retire(plan, probe);
        store.retireManaged(plan, probe);
        assertThat(incidents.detail(first.id()).status()).isEqualTo("FIRING");
        jdbc.update("UPDATE ai_ops_start SET status='RUNNING',run_id='active' WHERE session_id=?", first.sessionId());
        assertThat(incidents.detail(1L, first.id()).availableSessionIds()).isEmpty();
        assertThat(store.incidentSummary(1, plan, first.id()).sessionId()).isNull();
        assertThat(store.incidentSummary(2, plan, first.id())).isNull();
        assertThat(store.incidentSummary(1, plan + 1, first.id())).isNull();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,1,'Investigation',1)", first.sessionId());
        assertThat(incidents.detail(1L, first.id()).availableSessionIds()).containsExactly(first.sessionId());
        var summary = store.incidentSummary(1, plan, first.id());
        assertThat(summary.sessionId()).isEqualTo(first.sessionId());
        assertThat(summary.investigationStatus()).isEqualTo("RUNNING");
        assertThat(summary.status()).isEqualTo("FIRING");
        assertThat(summary.value()).isEqualTo(first.latest().value());
        assertThat(store.planSummary(plan).orElseThrow().latestIncident().id()).isEqualTo(Math.max(first.id(), cleared.id()));
        assertThat(context.findBySession(first.sessionId()).orElseThrow().active()).isTrue();
        evaluate(505);
        assertThat(context.findBySession(first.sessionId()).orElseThrow().latest().value()).isEqualTo(505);
        assertThat(store.incidentSummary(1, plan, first.id()).value()).isEqualTo(505);
        assertThat(store.incidentSummary(1, plan, cleared.id()).value()).isEqualTo(504);
        wake(false);
        evaluate(200);
        var recovered = incidents.detail(first.id());
        assertThat(recovered.status()).isEqualTo("RECOVERED");
        assertThat(recovered.recovery().value()).isEqualTo(200);
        wake(true);
        evaluate(503);
        assertThat(latest(high).previousSessionId()).isEqualTo(first.sessionId());
        assertThat(incidents.detail(1L, latest(high).id()).availableSessionIds()).containsExactly(first.sessionId());
        assertThat(latest(exact).previousSessionId()).isNull();
        assertThat(context.findBySession(first.sessionId()).orElseThrow().latest().value()).isEqualTo(200);
        assertThat(context.findBySession(first.sessionId()).orElseThrow().active()).isFalse();
    }

    @Test
    void stoppedSourceClosesOnlyTheExistingEpisodeAndWaitsForAFreshBreachOnResume() {
        var destinations = List.of("inapp", "slack");
        long high = create("GTE", 500, destinations);
        long low = create("LT", 500, destinations);
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenReturn(
                new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("one", PushOutcome.DELIVERED)));
        evaluate(503);
        var original = latest(high);

        // The same committed reading clears one condition and fires its sibling after the stop.
        long beforeStop = sample(200);
        switchSource(false);
        engine.evaluate(probe);
        delivery.sweep();
        var closed = incidents.detail(original.id());
        assertThat(closed.status()).isEqualTo("RECOVERED");
        assertThat(closed.recovery().runId()).isEqualTo(beforeStop);
        assertThat(closed.start().status()).isEqualTo("CANCELLED");
        assertThat(count("ai_ops_incident")).isOne();
        assertThat(count("ai_ops_start")).isOne();
        assertThat(count("monitor_delivery WHERE edge='RECOVERED' AND status='SKIPPED'")).isEqualTo(2);
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
        verify(channels).pushMessageDetailed(eq("slack"), anyString());

        switchSource(true);
        delivery.sweep();
        assertThat(count("ai_ops_start WHERE status='PENDING'")).isZero();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
        verifyNoMoreInteractions(channels);
        evaluate(201);
        var fresh = latest(low);
        assertThat(fresh.trigger().runId()).isGreaterThan(beforeStop);
        assertThat(fresh.start().status()).isEqualTo("PENDING");
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isEqualTo(2);
        verify(channels, times(2)).pushMessageDetailed(eq("slack"), anyString());
    }

    @Test
    void stoppedSourceStillChecksLivePlanScopeBeforeRecordingQueuedRecovery() {
        shell();
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        var previous = latest(trigger);
        sample(200);
        engine.evaluate(probe);
        switchSource(false);
        when(targets.current(any(), eq(1L), eq("a"), eq(7L))).thenReturn(false);
        delivery.sweep();
        var retired = incidents.detail(previous.id());
        assertThat(retired.status()).isEqualTo("RETIRED");
        assertThat(retired.recovery()).isNull();
        assertThat(retired.latest()).isEqualTo(previous.trigger());
        assertThat(count("monitor_delivery WHERE edge='RECOVERED' AND status='SKIPPED' AND error='SCOPE_CHANGED'")).isOne();
    }

    @Test
    void disabledOwnerDuringRecoveryRetiresOnlyThatEpisodeAndAllowsTheNextBreach() {
        long exact = create("EQ", 503, List.of("inapp"));
        long high = create("GTE", 500, List.of());
        evaluate(503);
        var previous = latest(exact);
        var uninterrupted = latest(high);
        when(targets.actorActive(1L)).thenReturn(false);
        evaluate(504);
        var retired = incidents.detail(previous.id());
        assertThat(retired.status()).isEqualTo("RETIRED");
        assertThat(retired.start().status()).isEqualTo("CANCELLED");
        assertThat(retired.recovery()).isNull();
        assertThat(retired.latest()).isEqualTo(previous.trigger());
        assertThat(count("monitor_subscription WHERE incident_id IS NOT NULL")).isOne();
        assertThat(incidents.detail(uninterrupted.id()).status()).isEqualTo("FIRING");
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
        when(targets.actorActive(1L)).thenReturn(true);
        evaluate(503);
        var next = latest(exact);
        assertThat(next.triggerEpisode()).isEqualTo(2);
        assertThat(next.id()).isNotEqualTo(previous.id());
        assertThat(next.start().status()).isEqualTo("PENDING");
        assertThat(next.previousSessionId()).isNull();
        assertThat(latest(high).id()).isEqualTo(uninterrupted.id());
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isEqualTo(2);
    }

    @Test
    void unavailableAuthorizationRetriesRecoveryBeforeTheNextBreach() {
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        var previous = latest(trigger);
        when(targets.actorActive(1L)).thenThrow(new BusinessException(503, "unavailable"));
        evaluate(200);
        assertThat(count("monitor_delivery WHERE edge='RECOVERED' AND status='PENDING'")).isOne();
        jdbc.update("UPDATE monitor_delivery SET available_at=TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP(6)) WHERE edge='RECOVERED'");
        doReturn(true).when(targets).actorActive(1L);
        evaluate(504);
        assertThat(incidents.detail(previous.id()).status()).isEqualTo("FIRING");
        assertThat(count("ai_ops_incident")).isOne();
        jdbc.update("UPDATE monitor_delivery SET available_at=CURRENT_TIMESTAMP(6) WHERE edge='RECOVERED'");
        delivery.sweep();
        assertThat(incidents.detail(previous.id()).recovery().value()).isEqualTo(200);
        assertThat(latest(trigger).trigger().value()).isEqualTo(504);
    }

    @Test
    void aPreviouslySkippedRecoveryCannotStrandTheNextEpisode() {
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        var previous = latest(trigger);
        sample(200);
        engine.evaluate(probe);
        jdbc.update("UPDATE monitor_delivery SET status='SKIPPED',error='SCOPE_CHANGED' WHERE edge='RECOVERED'");
        evaluate(504);
        assertThat(incidents.detail(previous.id()).status()).isEqualTo("RETIRED");
        assertThat(latest(trigger).trigger().value()).isEqualTo(504);
        assertThat(latest(trigger).start().status()).isEqualTo("PENDING");
    }

    @Test
    void cancelledUnadmittedStartRearmsOnlyAfterFreshBreachAndNeverAfterAChatSnapshot() {
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        var initial = latest(trigger);
        wake(false);
        worker.sweep();
        assertThat(latest(trigger).start().status()).isEqualTo("CANCELLED");
        long inFlight = sample(504);
        wake(true);
        engine.evaluate(probe);
        delivery.sweep();
        assertThat(latest(trigger).start().status()).isEqualTo("CANCELLED");
        evaluate(505);
        var rearmed = latest(trigger);
        assertThat(rearmed.id()).isEqualTo(initial.id());
        assertThat(rearmed.sessionId()).isEqualTo(initial.sessionId());
        assertThat(rearmed.trigger()).isEqualTo(initial.trigger());
        assertThat(rearmed.latest().runId()).isGreaterThan(inFlight);
        assertThat(rearmed.start().status()).isEqualTo("PENDING");
        assertThat(count("ai_ops_start")).isOne();
        snapshot(initial.sessionId());
        worker.sweep();
        wake(false);
        wake(true);
        evaluate(506);
        assertThat(latest(trigger).start().status()).isEqualTo("INTERRUPTED");
        verifyNoInteractions(chat);
    }

    @Test
    void commandFenceCancelsOnlyTheSelectedPendingSubscriptionAndKeepsOneStartOnFastResume() {
        long trigger = create("GTE", 500, List.of("inapp"));
        long sibling = create("EQ", 503, List.of());
        evaluate(503);
        var original = latest(trigger);
        tx.executeWithoutResult(status -> commands.subscriptionEnabled(1, original.subscriptionId(), 1, false));
        assertThat(latest(trigger).start().status()).isEqualTo("CANCELLED");
        assertThat(latest(sibling).start().status()).isEqualTo("PENDING");
        tx.executeWithoutResult(status -> commands.subscriptionEnabled(1, original.subscriptionId(), 2, true));
        evaluate(503);
        assertThat(latest(trigger).start().status()).isEqualTo("PENDING");
        assertThat(latest(trigger).sessionId()).isEqualTo(original.sessionId());
        assertThat(latest(trigger).subscriptionVersion()).isEqualTo(3);
        assertThat(count("ai_ops_start")).isEqualTo(2);
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
    }

    @Test
    void failedQueueRollsBackIncidentAndCursorAndDoesNotBlockAnotherSubscription() {
        create("GTE", 500, List.of("inapp"));
        sample(503);
        engine.evaluate(probe);
        var failing = new AiOpsStore(jdbc, new ObjectMapper().findAndRegisterModules()) {
            @Override
            String queue(PlanRow plan, Long incidentId, String session, OpsStartOrigin origin) {
                super.queue(plan, incidentId, session, origin);
                throw new IllegalStateException("simulated transaction failure");
            }
        };
        new MonitorTriggerDelivery(failing, targets, tx, new ChatNotificationService(jdbc, new SensitiveDataFilter()),
                channels).sweep();
        assertThat(count("ai_ops_incident")).isZero();
        assertThat(count("ai_ops_start")).isZero();
        assertThat(count("monitor_subscription WHERE incident_id IS NOT NULL OR plan_id IS NOT NULL AND last_episode<>0")).isZero();
        assertThat(count("monitor_delivery WHERE status='PENDING' AND attempts=1")).isOne();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
        jdbc.update("UPDATE monitor_delivery SET available_at=CURRENT_TIMESTAMP(6) WHERE status='PENDING'");
        delivery.sweep();
        assertThat(count("ai_ops_incident")).isOne();
        assertThat(count("ai_ops_start")).isOne();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
    }

    @Test
    void rechecksCollectionEvenIfTriggerWasRepointedInLockstepAndRawEvidenceWasTrimmed() {
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        jdbc.update("DELETE FROM monitor_metric_point WHERE probe_id=?", probe);
        jdbc.update("DELETE FROM monitor_probe_run WHERE probe_id=?", probe);
        jdbc.update("UPDATE monitor_probe SET collection_revision=2 WHERE id=?", probe);
        jdbc.update("UPDATE monitor_trigger SET collection_revision=2 WHERE id=?", trigger);
        worker.sweep();
        assertThat(latest(trigger).start().status()).isEqualTo("CANCELLED");
        verifyNoInteractions(chat);
    }

    @Test
    void pauseDuringModelResolutionBlocksAdmissionAndAChangedGrantRejectsBind() {
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        when(models.resolveModel(null, null)).thenAnswer(call -> {
            wake(false);
            return null;
        }).thenReturn(null);
        worker.sweep();
        verifyNoInteractions(chat);
        assertThat(latest(trigger).start().status()).isEqualTo("CANCELLED");
        wake(true);
        evaluate(505);
        var row = latest(trigger);
        doAnswer(call -> {
            snapshot(row.sessionId());
            jdbc.update("UPDATE monitor_subscription SET authorized_metric='body_bytes' WHERE id=?", row.subscriptionId());
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept("admitted", row.sessionId());
            return null;
        }).when(chat).startOperationsRun(any(), eq(1L), eq("ai-ops"), any());
        worker.sweep();
        assertThat(latest(trigger).start().runId()).isNull();
        assertThat(latest(trigger).start().status()).isEqualTo("FAILED");
        verify(chat).startOperationsRun(any(), eq(1L), eq("ai-ops"), any());
    }

    @Test
    void definitiveNonSendsDoNotRearmSendAnOrphanRecoveryOrBlockRemoval() {
        long trigger = create("GTE", 500, List.of("slack", "discord", "telegram"));
        when(channels.pushMessageDetailed(eq("slack"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.CHANNEL_NOT_RUNNING, Map.of()));
        when(channels.pushMessageDetailed(eq("discord"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.NO_TARGETS, Map.of()));
        when(channels.pushMessageDetailed(eq("telegram"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.PUSH_FAILED, Map.of("one", PushOutcome.PUSH_FAILED)));
        evaluate(503);
        evaluate(504);
        assertThat(jdbc.queryForList("SELECT error FROM monitor_delivery WHERE status='DONE' AND error IS NOT NULL",
                String.class)).containsExactlyInAnyOrder("CHANNEL_NOT_RUNNING", "NO_TARGETS", "PUSH_FAILED");
        evaluate(200);
        verify(channels, times(3)).pushMessageDetailed(anyString(), anyString());
        assertThat(count("monitor_delivery WHERE status='UNKNOWN'")).isZero();
        tx.executeWithoutResult(status -> commands.delete(1, trigger, 1));
        assertThat(count("monitor_trigger WHERE retired=TRUE")).isOne();
    }

    @Test
    void partialWithOnlyKnownOutcomesIsFinal() {
        long trigger = create("GTE", 500, List.of("slack"));
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenReturn(new ChannelMessageRouter.PushReceipt(
                PushOutcome.DELIVERED, Map.of("one", PushOutcome.DELIVERED, "two", PushOutcome.PUSH_FAILED)));
        evaluate(503);
        assertThat(count("monitor_delivery WHERE status='SENT' AND error='PARTIAL'")).isOne();
        tx.executeWithoutResult(status -> commands.delete(1, trigger, 1));
    }

    @Test
    void onlyTheOwnerCanAcknowledgeAnUnknownSendAndTheAuditMustCommitWithIt() {
        long trigger = create("GTE", 500, List.of("slack"));
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenReturn(new ChannelMessageRouter.PushReceipt(
                PushOutcome.UNKNOWN, Map.of("one", PushOutcome.UNKNOWN)));
        evaluate(503);
        var owner = new ActiveUser(1L, "owner");
        var other = new ActiveUser(2L, "other");
        when(targets.actorActive(2L)).thenReturn(true);
        var audit = mock(AuditLogService.class);
        var api = new MonitorDeliveryController(store, targets, audit);
        assertThat(api.unknown(probe, 0, other).getData()).isEmpty();
        var unknown = api.unknown(probe, 0, owner).getData().get(0);
        long id = unknown.id();
        var ack = new MonitorDeliveryController.Acknowledgment(unknown.subscriptionId(), unknown.bindingRevision());
        assertThatThrownBy(() -> tx.execute(s -> api.acknowledge(probe, id, ack, other)))
                .hasMessage("MONITOR_PROBE_NOT_FOUND");
        var wrong = new MonitorDeliveryController.Acknowledgment(unknown.subscriptionId(), unknown.bindingRevision() + 1);
        assertThatThrownBy(() -> tx.execute(s -> api.acknowledge(probe, id, wrong, owner)))
                .hasMessage("MONITOR_DELIVERY_CHANGED");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> commands.delete(1, trigger, 1)))
                .hasMessage("MONITOR_DELIVERY_PENDING");
        verifyNoInteractions(audit);
        doThrow(new IllegalStateException("audit failed")).doNothing().when(audit)
                .logSync(anyLong(), anyString(), anyString(), anyString(), anyString(), anyString(), isNull(), anyString());
        assertThatThrownBy(() -> tx.execute(s -> api.acknowledge(probe, id, ack, owner))).hasMessage("audit failed");
        assertThat(api.unknown(probe, 0, owner).getData()).containsExactly(unknown);
        tx.executeWithoutResult(s -> api.acknowledge(probe, id, ack, owner));
        tx.executeWithoutResult(s -> api.acknowledge(probe, id, ack, owner));
        verify(audit, times(2)).logSync(eq(1L), eq("owner"), eq("MONITOR_ACK_UNKNOWN"), eq("monitor_delivery"),
                eq(String.valueOf(id)), eq(store.json(unknown)), isNull(), eq("success"));
        assertThat(api.unknown(probe, 0, owner).getData()).isEmpty();
        assertThat(count("monitor_delivery WHERE status='DONE' AND error='ACK_UNKNOWN'")).isOne();
        evaluate(504);
        verify(channels).pushMessageDetailed(eq("slack"), anyString());
        tx.executeWithoutResult(s -> commands.delete(1, trigger, 1));
    }

    @Test
    void independentInAppFactsAndUncertainChannelSendAreNeverReplayed() {
        create("GTE", 500, List.of("inapp", "slack"));
        create("EQ", 503, List.of("inapp"));
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(count("monitor_delivery WHERE status='SENDING'")).isOne();
            throw new IllegalStateException("provider credential");
        });
        evaluate(503);
        delivery.sweep();
        assertThat(count("monitor_delivery WHERE status='UNKNOWN' AND error='UNKNOWN'")).isOne();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isEqualTo(2);
        assertThat(count("ai_ops_start")).isEqualTo(2);
        verify(channels).pushMessageDetailed(eq("slack"), anyString());
        jdbc.update("""
                UPDATE monitor_delivery SET status='SENDING',available_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                WHERE status='UNKNOWN'
                """);
        delivery.sweep();
        assertThat(count("monitor_delivery WHERE error='SEND_INTERRUPTED'")).isOne();
        verifyNoMoreInteractions(channels);
        doReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("one", PushOutcome.DELIVERED,
                "two", PushOutcome.UNKNOWN))).when(channels).pushMessageDetailed(eq("slack"), anyString());
        evaluate(200);
        assertThat(count("monitor_delivery WHERE status='UNKNOWN' AND error='PARTIAL'")).isOne();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isEqualTo(4);
    }

    @Test
    void aLateReceiptCanResolveAnExpiredSendWithoutReplayingIt() {
        create("GTE", 500, List.of("slack"));
        when(channels.pushMessageDetailed(eq("slack"), anyString())).thenAnswer(call -> {
            jdbc.update("""
                    UPDATE monitor_delivery SET available_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6))
                    WHERE status='SENDING'
                    """);
            delivery.sweep();
            assertThat(count("monitor_delivery WHERE status='UNKNOWN' AND error='SEND_INTERRUPTED'")).isOne();
            return new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of("one", PushOutcome.DELIVERED));
        });
        evaluate(503);
        assertThat(count("monitor_delivery WHERE status='SENT' AND attempts=1 AND error IS NULL")).isOne();
        verify(channels).pushMessageDetailed(eq("slack"), anyString());
    }

    @Test
    void shellSubscriptionCannotGrantHostToolsOrRepairAndRequiresPinnedGeneration() {
        shell();
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        var incident = latest(trigger);
        OpsChatAdmission.bind(jdbc, incident.sessionId(), "bound");
        assertThat(store.admittedStart(incident.sessionId(), 1, false)).isPresent();
        assertThat(context.findBySession(incident.sessionId()).orElseThrow().active()).isTrue();
        var binding = new AiOpsRepairScope.Binding(1, incident.sessionId(), plan, incident.id(), "a", 7);
        assertThat(context.resolveRepairScope(binding, false)).isEmpty();
        var access = new AiOpsSessionAccess(store, targets, context);
        var tools = new AiOpsSessionTools(access, store, mock(AiOpsRules.class), incidents, context,
                mock(AiOpsNativeMonitors.class), mock(MonitorSourceDecisions.class));
        var actor = new AiToolContext(1L, null, incident.sessionId(), new AiToolContext.Global())
                .withLinks(ChatSessionLinks.read(jdbc, incident.sessionId()));
        assertThat(tools.callbacks(actor).orElseThrow()).extracting(tool -> tool.getToolDefinition().name())
                .containsExactly("readOpsIncident");
        var metric = tools.callbacks(actor).orElseThrow()[0];
        assertThat(metric.call("{}")).contains("latestValid", "metric", "503").doesNotContain("probeId", "sessionId", "agentId", "relatedEvidence");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,review_incident_ref) VALUES ('review',1,'Review',0,?)",
                "ops:" + incident.id());
        var review = new AiToolContext(1L, null, "review", new AiToolContext.Global(),
                com.easyshell.server.ai.context.ChatExecutionMode.PLAN, ChatSessionLinks.read(jdbc, "review"));
        var projection = tools.metricCallbacks(review, context.reviewSubscription(review))[0];
        assertThat(projection.call("{}")).isEqualTo(metric.call("{}"));
        assertThatThrownBy(() -> tools.new IncidentRead(actor).readOpsIncident()).hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> tools.new IncidentRead(actor).readOpsNetworkProbe(probe))
                .hasMessage("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        jdbc.update("UPDATE host_identity SET generation=8 WHERE agent_id='a'");
        assertThat(context.findBySession(incident.sessionId()).orElseThrow().active()).isFalse();
        assertThatThrownBy(() -> metric.call("{}")).hasStackTraceContaining("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
        assertThatThrownBy(() -> projection.call("{}")).hasStackTraceContaining("AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }

    @Test
    @SuppressWarnings("unchecked")
    void returningWithTheSameHostGenerationDoesNotReviveTheFormerIncident() {
        shell();
        long trigger = create("GTE", 500, List.of("inapp"));
        evaluate(503);
        var initial = latest(trigger);
        var reconciler = new AiOpsRuleReconciler(store, targets, mock(ObjectProvider.class), tx,
                mock(AiOpsNativeMonitors.class));
        when(targets.generations(any(), eq(1L))).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> reconciler.reconcile(plan)).hasMessage("unavailable");
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("FIRING");
        doReturn(Map.of()).when(targets).generations(any(), eq(1L));
        when(targets.current(any(), eq(1L), eq("a"), eq(7L))).thenReturn(false);
        reconciler.reconcile(plan);
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("RETIRED");
        assertThat(incidents.detail(initial.id()).start().status()).isEqualTo("CANCELLED");
        when(targets.current(any(), eq(1L), eq("a"), eq(7L))).thenReturn(true);
        evaluate(504);
        var returned = latest(trigger);
        assertThat(returned.id()).isNotEqualTo(initial.id());
        assertThat(returned.bindingRevision()).isGreaterThan(initial.bindingRevision());
        assertThat(returned.previousSessionId()).isNull();
        assertThat(count("ai_chat_notification WHERE kind='MONITOR_ALERT'")).isOne();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aMetricSessionCannotInheritThePlansCollectorApproval() {
        var definition = store.plan(plan, false).definition().withApprovals(List.of("LOW"));
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=?", store.json(definition), plan);
        long trigger = create("GTE", 500, List.of());
        evaluate(503);
        String incident = latest(trigger).sessionId();
        String manual = store.queue(store.plan(plan, false), null, AiOpsStore.newSession(false), OpsStartOrigin.manual(1));
        var approval = new AiOpsAutoApproval(store, mock(ObjectProvider.class));
        var metric = new OpsApprovalWait(store, incident).collector("metric", 1);
        var configuration = new OpsApprovalWait(store, manual).collector("manual", 2);
        tx.executeWithoutResult(s -> {
            assertThat(approval.allows(metric, DispatchSource.chatSession(incident, null))).isFalse();
            assertThat(approval.allows(metric, DispatchSource.chatSession(manual, null))).isFalse();
            assertThat(approval.allows(configuration, DispatchSource.chatSession(manual, null))).isTrue();
        });
    }

    @Test
    void legacyFenceAllowsRecoveryWhilePausedAndLeavesExplicitConfigurationAlone() {
        jdbc.update("INSERT INTO ai_ops_network_probe(plan_id,probe_id,link_version,linked) VALUES(?,?,1,TRUE)", plan, probe);
        store.initializeSignal(plan, 1, probe);
        legacy(1, 503);
        var initial = incidents.list(plan, null, 10).get(0);
        var row = store.plan(plan, false);
        String automatic = store.queue(row, null, "opaque", OpsStartOrigin.automatic(row));
        wake(false);
        legacy(2, 200);
        legacy(3, 503);
        assertThat(incidents.detail(initial.id()).status()).isEqualTo("RECOVERED");
        assertThat(incidents.list(plan, null, 10)).hasSize(1);
        when(targets.generations(any(), eq(1L))).thenReturn(Map.of("a", 7L));
        store.queue(store.plan(plan, false), null, "ops_config_auto_1_manual", OpsStartOrigin.manual(1));
        worker.sweep();
        assertThat(store.start(automatic).orElseThrow().status()).isEqualTo("CANCELLED");
        verify(chat).startOperationsRun(any(), eq(1L), eq("ai-ops"), any());
        wake(true);
        legacy(3, 503);
        assertThat(incidents.list(plan, null, 10)).hasSize(1);
        jdbc.update("UPDATE ai_ops_signal_state SET after_run_id=4 WHERE plan_id=?", plan);
        legacy(4, 503);
        assertThat(incidents.list(plan, null, 10)).hasSize(1);
        legacy(5, 503);
        assertThat(incidents.list(plan, null, 10)).hasSize(2);
    }

    @Test
    void automaticConfigurationCannotBindAcrossAnEntirePauseCycle() {
        when(targets.generations(any(), eq(1L))).thenReturn(Map.of("a", 7L));
        var row = store.plan(plan, false);
        String automatic = store.queue(row, null, "opaque", OpsStartOrigin.automatic(row));
        doAnswer(call -> {
            wake(false);
            wake(true);
            BiConsumer<String, String> bind = call.getArgument(3);
            bind.accept("stale", automatic);
            return null;
        }).when(chat).startOperationsRun(any(), eq(1L), eq("ai-ops"), any());
        worker.sweep();
        var start = store.start(automatic).orElseThrow();
        assertThat(start.runId()).isNull();
        assertThat(start.status()).isIn("FAILED", "CANCELLED");
        verify(chat).startOperationsRun(any(), eq(1L), eq("ai-ops"), any());
    }

    private void shell() {
        jdbc.update("INSERT INTO agent(id,hostname,ip,status) VALUES('a','a','192.0.2.1',1)");
        jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES('a',7,1)");
        jdbc.update("""
                UPDATE monitor_probe SET kind='SHELL',target='a',config_json=NULL,target_agent_id='a',target_generation=7,
                    result_contract_json='{"metrics":[{"key":"status_code","unit":"code"}]}',consume_shell_version=1 WHERE id=?
                """, probe);
        when(targets.current(any(), eq(1L), eq("a"), eq(7L))).thenReturn(true);
    }

    private void legacy(long id, double value) {
        tx.executeWithoutResult(status -> incidents.observe(new MonitorObservation(probe, 0, id, "HTTP",
                "https://example.test/status", null, null, LocalDateTime.now().plusSeconds(id), null,
                Map.of("status_code", new Metric("status_code", value, "code")))));
    }

    private void snapshot(String session) {
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES('admitted',?,'RUNNING',1,0,'',FALSE,'[]',FALSE)
                """, session);
    }

    private long create(String comparator, double threshold, List<String> destinations) {
        return tx.execute(status -> commands.create(1, probe, new MonitorTriggerCommands.Input(comparator, 0, null,
                "Check " + comparator, "status_code", comparator, threshold, 1, null, 1, true, List.of(plan),
                destinations, null)));
    }

    private void wake(boolean enabled) {
        tx.executeWithoutResult(status -> commands.wake(1, plan, store.plan(plan, false).wakeVersion(), enabled));
    }

    private void switchSource(boolean enabled) {
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM monitor_probe WHERE id=? FOR UPDATE", Long.class, probe);
            new MonitorSourceFence(store).apply(probe, enabled);
            jdbc.update("UPDATE monitor_probe SET enabled=?,version=version+1 WHERE id=?", enabled, probe);
        });
    }

    private Incident latest(long triggerId) {
        return incidents.list(plan, null, 10).stream().filter(row -> row.triggerId() == triggerId).findFirst().orElseThrow();
    }

    private int count(String from) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + from, Integer.class);
    }

    private void evaluate(int value) {
        sample(value);
        engine.evaluate(probe);
        delivery.sweep();
    }

    private long sample(int value) {
        return tx.execute(status -> {
            long version = jdbc.queryForObject("SELECT version FROM monitor_probe WHERE id=?", Long.class, probe);
            long id = store.insert("""
                    INSERT INTO monitor_probe_run(probe_id,probe_version,status,finished_at,result_json)
                    VALUES(?,?,'HEALTHY',CURRENT_TIMESTAMP(6),?)
                    """, probe, version, store.json(Map.of("status_code", new Metric("status_code", (double) value, "code"))));
            jdbc.update("""
                    INSERT INTO monitor_metric_point(probe_id,run_id,metric_key,value_double,unit) VALUES(?,?,'status_code',?,'code')
                    """, probe, id, value);
            engine.completed(new MonitorRunCompleted(probe, version, id, true));
            return id;
        });
    }
}
