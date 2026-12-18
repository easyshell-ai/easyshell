package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.ChannelMessageRouter.PushReceipt;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorTriggerEngine.Payload;

/** One committed intent per binding, episode and edge. The probe is the common ordering lock. */
@Component
@RequiredArgsConstructor
@Slf4j
class MonitorTriggerDelivery {
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final TransactionTemplate transactions;
    private final ChatNotificationService notifications;
    private final ChannelMessageRouter channels;
    private final ThreadPoolExecutor pushes = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), work -> new Thread(work, "monitor-notification"));

    private record Candidate(long id, long subscription, Long plan, long probe, String destination) {}
    record Edge(long id, long subscriptionVersion, long binding, long triggerVersion, long episode,
                long run, boolean recovery, Payload payload) {}
    private record Push(long id, String channel, String message) {}
    private record Outcome(String status, String error) {
        static Outcome from(PushReceipt receipt) {
            if (receipt.outcome() == PushOutcome.UNKNOWN || receipt.targets().containsValue(PushOutcome.UNKNOWN)) {
                return new Outcome("UNKNOWN", receipt.partial() ? "PARTIAL" : "UNKNOWN");
            }
            if (receipt.outcome() == PushOutcome.DELIVERED) {
                return new Outcome("SENT", receipt.partial() ? "PARTIAL" : null);
            }
            // A preflight refusal or an explicit rejection is final. SKIPPED would rearm on the next breach.
            return new Outcome("DONE", receipt.outcome().name());
        }
    }

    @Scheduled(fixedDelayString = "${easyshell.monitor.delivery-ms:2000}", initialDelay = 2000)
    public void tick() {
        sweep(pushes);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void sweep() {
        sweep(Runnable::run);
    }

    private void sweep(Executor external) {
        // A blocked network provider must not fill every slot ahead of local notifications and AI.
        drain(false, external);
        drain(true, external);
    }

    private void drain(boolean remote, Executor external) {
        var candidates = store.jdbc.query("""
                SELECT d.id,d.subscription_id,s.plan_id,t.probe_id,s.destination
                FROM monitor_delivery d LEFT JOIN monitor_subscription s ON s.id=d.subscription_id
                LEFT JOIN monitor_trigger t ON t.id=s.trigger_id
                WHERE d.status IN ('PENDING','SENDING') AND d.available_at<=CURRENT_TIMESTAMP(6)
                  AND (s.plan_id IS NULL AND s.destination IS NOT NULL AND s.destination<>'NOTIFY:inapp')=?
                  AND NOT EXISTS (SELECT 1 FROM monitor_delivery prior
                      WHERE prior.subscription_id=d.subscription_id AND prior.id<d.id
                      AND prior.status IN ('PENDING','SENDING') AND prior.available_at>CURRENT_TIMESTAMP(6))
                ORDER BY d.id LIMIT 48
                """, (rs, n) -> new Candidate(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class),
                rs.getLong(4), rs.getString(5)), remote);
        for (var candidate : candidates) {
            if (!remote) {
                process(candidate);
            } else {
                try {
                    external.execute(() -> process(candidate));
                } catch (RejectedExecutionException full) {
                    // No claim was made. Leave external work on disk for the next sweep.
                    return;
                }
            }
        }
    }

    private void process(Candidate candidate) {
        try {
            Push claimed = transactions.execute(status -> consume(candidate, false));
            if (claimed == null) return;
            // Recheck after the durable SENDING commit. No transaction is held across a channel call.
            Push push = transactions.execute(status -> consume(candidate, true));
            if (push != null) send(push);
        } catch (RuntimeException failure) {
            log.warn("Monitor delivery deferred id={} type={}", candidate.id(), failure.getClass().getSimpleName());
            try {
                store.jdbc.update("""
                        UPDATE monitor_delivery SET attempts=attempts+1,error='DELIVERY_DEFERRED',
                            available_at=TIMESTAMPADD(SECOND,15,CURRENT_TIMESTAMP(6))
                        WHERE id=? AND status='PENDING' AND available_at<=CURRENT_TIMESTAMP(6)
                        """, candidate.id());
            } catch (RuntimeException unavailable) {
                log.warn("Monitor delivery backoff unavailable id={}", candidate.id());
            }
        }
    }

    private Push consume(Candidate candidate, boolean sending) {
        PlanRow plan = candidate.plan() == null ? null : store.findPlan(candidate.plan(), true).orElse(null);
        store.jdbc.queryForList("SELECT id FROM monitor_probe WHERE id=? FOR UPDATE", Long.class, candidate.probe());
        if (!sending) {
            // A crash after an external send claim is ambiguous. Expiry never gives another worker send rights.
            if (store.jdbc.update("""
                    UPDATE monitor_delivery SET status='UNKNOWN',error='SEND_INTERRUPTED'
                    WHERE id=? AND status='SENDING' AND available_at<=CURRENT_TIMESTAMP(6)
                    """, candidate.id()) != 0) return null;
        }
        String expected = sending ? "SENDING" : "PENDING";
        Edge edge = store.optional("""
                SELECT d.* FROM monitor_delivery d WHERE d.id=? AND d.subscription_id=? AND d.status=?
                  AND (d.available_at>CURRENT_TIMESTAMP(6))=?
                  AND NOT EXISTS (SELECT 1 FROM monitor_delivery prior
                      WHERE prior.subscription_id=d.subscription_id AND prior.id<d.id
                          AND prior.status IN ('PENDING','SENDING'))
                FOR UPDATE
                """, (rs, n) -> new Edge(rs.getLong("id"), rs.getLong("subscription_version"),
                rs.getLong("binding_revision"), rs.getLong("trigger_version"), rs.getLong("episode"),
                rs.getLong("run_id"), "RECOVERED".equals(rs.getString("edge")),
                store.read(rs.getString("payload_json"), Payload.class)), candidate.id(), candidate.subscription(),
                expected, sending).orElse(null);
        if (edge == null) return null;
        boolean incidentRecovery = plan != null && edge.recovery();
        var scope = MonitorDeliveryScope.find(store, candidate.subscription(),
                incidentRecovery ? edge.episode() : null).orElse(null);
        if (!matches(candidate, scope, edge)) {
            finish(edge.id(), expected, "SKIPPED", "SCOPE_CHANGED");
            return null;
        }
        boolean authorized = scope.authorized(store, targets, plan);
        // Pausing wakeups does not pause recovery. Revocation closes the exact episode without recording new data.
        if (incidentRecovery) {
            boolean recovered = new MonitorIncidentDelivery(store, scope, plan).recover(edge, authorized);
            finish(edge.id(), expected, recovered ? "DONE" : "SKIPPED",
                    recovered ? null : authorized ? "EPISODE_CHANGED" : "SCOPE_CHANGED");
            return null;
        }
        if (!authorized || !scope.accepts(edge.payload(), edge.subscriptionVersion(), edge.triggerVersion(), plan)
                || edge.recovery() && !notified(scope, edge)) {
            finish(edge.id(), expected, "SKIPPED", "SCOPE_CHANGED");
            return null;
        }
        if (plan != null) {
            boolean accepted = new MonitorIncidentDelivery(store, scope, plan).fire(edge);
            finish(edge.id(), expected, accepted ? "DONE" : "SKIPPED", accepted ? null : "EPISODE_CHANGED");
            return null;
        }
        return notify(scope, edge, sending);
    }

    private boolean matches(Candidate candidate, MonitorDeliveryScope scope, Edge edge) {
        var payload = edge.payload();
        return scope != null && scope.source().id() == candidate.probe() && edge.binding() == scope.sub().binding()
                && Objects.equals(candidate.plan(), scope.sub().planId())
                && Objects.equals(candidate.destination(), scope.sub().destination())
                && edge.episode() > 0 && edge.episode() <= scope.episode()
                && !(edge.recovery() && edge.episode() == scope.episode() && scope.firing())
                && payload != null && scope.matches(payload.evidence(), payload.collectionRevision())
                && payload.evidence().runId() == edge.run() && scope.edge(payload.evidence(), edge.recovery());
    }

    private boolean notified(MonitorDeliveryScope scope, Edge edge) {
        // No recovery message for an alert that definitively never reached any destination.
        return scope.lastEpisode() == edge.episode() && store.optional("""
                SELECT id FROM monitor_delivery WHERE subscription_id=? AND binding_revision=? AND episode=?
                  AND edge='FIRING' AND (status IN ('SENT','UNKNOWN') OR (status='DONE' AND error='ACK_UNKNOWN'))
                """, (rs, n) -> rs.getLong(1), scope.sub().id(), edge.binding(), edge.episode()).isPresent();
    }

    private Push notify(MonitorDeliveryScope scope, Edge edge, boolean sending) {
        String channel = scope.sub().destination().substring("NOTIFY:".length());
        if (channel.isBlank() || !channel.equals(ChannelMessageRouter.normalizeChannelKey(channel))) {
            finish(edge.id(), sending ? "SENDING" : "PENDING", "SKIPPED", "INVALID_CHANNEL");
            return null;
        }
        var evidence = edge.payload().evidence();
        String title = (edge.recovery() ? "Monitor recovered: " : "Monitor alert: ") + scope.name();
        String body = evidence.metric() + " " + evidence.comparator() + " " + evidence.threshold()
                + "; current value: " + evidence.value();
        String key = "monitor:" + scope.sub().id() + ":" + edge.binding() + ":" + edge.episode()
                + ":" + (edge.recovery() ? "RECOVERED" : "FIRING") + ":" + scope.sub().destination();
        if (!sending) {
            store.jdbc.update("""
                    UPDATE monitor_delivery SET status='SENDING',attempts=attempts+1,error=NULL,
                        available_at=TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP(6)) WHERE id=?
                    """, edge.id());
        }
        if ("inapp".equals(channel)) {
            // This channel is transactional and deduplicates on (owner, key); a failed write is safe to retry.
            var event = NoticeEvent.monitor(edge.recovery(), scope.name(), evidence.metric(), evidence.comparator(),
                    evidence.threshold(), evidence.value());
            if (!notifications.monitorAlert(scope.owner(), evidence.probeId(), title, body, key, event)) {
                throw new IllegalStateException("Monitor notification was not recorded");
            }
            finish(edge.id(), "SENDING", "SENT", null);
        }
        if (!edge.recovery() && (sending || "inapp".equals(channel))) {
            store.jdbc.update("UPDATE monitor_subscription SET last_episode=? WHERE id=?", edge.episode(), scope.sub().id());
        }
        return "inapp".equals(channel) ? null : new Push(edge.id(), channel, title + "\n" + body);
    }

    private void send(Push push) {
        Outcome outcome;
        try {
            outcome = Outcome.from(channels.pushMessageDetailed(push.channel(), push.message()));
        } catch (RuntimeException uncertain) {
            // Exception text may contain endpoint credentials or provider responses.
            outcome = new Outcome("UNKNOWN", "UNKNOWN");
        }
        // A slow original sender can still supply a definitive receipt after another sweep marked it unknown.
        store.jdbc.update("""
                UPDATE monitor_delivery SET status=?,error=?
                WHERE id=? AND (status='SENDING' OR (status='UNKNOWN' AND error='SEND_INTERRUPTED')
                    OR (status='DONE' AND error='ACK_UNKNOWN' AND ?<>'UNKNOWN'))
                """, outcome.status(), outcome.error(), push.id(), outcome.status());
    }

    private void finish(long id, String expected, String state, String error) {
        store.jdbc.update("""
                UPDATE monitor_delivery SET attempts=attempts+CASE WHEN status='PENDING' THEN 1 ELSE 0 END,status=?,error=?
                WHERE id=? AND status=?
                """, state, error, id, expected);
    }

    @PreDestroy
    void shutdown() {
        pushes.shutdownNow();
    }
}
