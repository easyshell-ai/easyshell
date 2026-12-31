package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.query.ListQuery;
import com.easyshell.server.monitor.service.MonitorObservation;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.*;

@Service
@RequiredArgsConstructor
class AiOpsIncidents {
    private static final Duration REFRESH = Duration.ofMinutes(5);
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final AiOpsIncidentContext contexts;
    private final AiOpsFaultGroups groups;

    private record Binding(PlanRow plan, Long ruleId, Long relatedRuleId, long version, String agent, Long generation,
                           boolean trusted) {
        AiOpsFaultGroups.Key groupKey() {
            if (ruleId == null || !trusted) return null;
            return new AiOpsFaultGroups.Key(plan.id(), relatedRuleId == null ? ruleId : relatedRuleId, agent, generation);
        }
    }
    private record Signal(long planVersion, long bindingVersion, Long probeVersion, long afterRunId, Long lastRunId,
                          LocalDateTime lastObservedAt, Long incidentId) {}
    private record Previous(String session, LocalDateTime startedAt) {}

    List<Incident> list(Long planId, String hostId, int limit) {
        return list(planId, hostId, null, limit);
    }

    List<Incident> list(Long planId, String hostId, String repairStatus, int limit) {
        return list(null, planId, hostId, repairStatus, limit);
    }

    @Transactional(readOnly = true)
    public List<Incident> list(Long viewer, Long planId, String hostId, String repairStatus, int limit) {
        return views(store.incidents(viewer, planId, hostId, repairStatus, null, Math.min(Math.max(limit, 1), 500), 0, ListQuery.EMPTY));
    }

    @Transactional(readOnly = true)
    public IncidentPage page(Long planId, String hostId, String repairStatus, String eventStatus, int page, int size) {
        return page(null, planId, hostId, repairStatus, eventStatus, page, size, ListQuery.EMPTY);
    }

    @Transactional(readOnly = true)
    public IncidentPage page(Long viewer, Long planId, String hostId, String repairStatus, String eventStatus, int page, int size) {
        return page(viewer, planId, hostId, repairStatus, eventStatus, page, size, ListQuery.EMPTY);
    }

    @Transactional(readOnly = true)
    public IncidentPage page(Long viewer, Long planId, String hostId, String repairStatus, String eventStatus, int page, int size, ListQuery grid) {
        // Totals reflect the selected scope, independent of page and status tab.
        var counts = store.incidentCounts(viewer, planId, hostId, repairStatus, grid);
        long total = eventStatus == null ? counts.values().stream().mapToLong(Long::longValue).sum()
                : counts.getOrDefault(eventStatus, 0L);
        int limit = Math.min(Math.max(size, 1), 100);
        int current = (int) Math.max(1, Math.min(page, (total + limit - 1) / limit));
        var items = views(store.incidents(viewer, planId, hostId, repairStatus, eventStatus, limit, (current - 1L) * limit, grid));
        return new IncidentPage(items, counts, current);
    }

    Incident detail(long id) {
        return detail(null, id);
    }

    Incident detail(Long viewer, long id) {
        var row = store.incident(id).filter(i -> viewer == null || i.actorId() == viewer)
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND"));
        // A session ID is reserved before admission. Short episodes can recover without ever starting a chat.
        var available = store.jdbc.queryForList("""
                SELECT c.id FROM ai_chat_session c JOIN ai_ops_start s ON s.session_id=c.id AND s.actor_id=c.user_id
                WHERE c.user_id=? AND s.plan_id=? AND s.run_id IS NOT NULL AND s.incident_id IS NOT NULL
                  AND c.id IN (?,?)
                """, String.class, row.actorId(), row.planId(), row.sessionId(), row.previousSessionId());
        var incidents = List.of(row);
        var progress = store.incidentProgress(row.actorId(), row.planId(), row.id())
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_INCIDENT_NOT_FOUND"));
        var summary = progress.summary();
        if (summary.sessionId() != null && !available.contains(summary.sessionId())) {
            available.add(summary.sessionId());
        }
        return row.view(store.incidentStarts(incidents).get(id), groups.evidence(incidents).getOrDefault(id, List.of()),
                summary.repairStatus(), available, progress);
    }

    private List<Incident> views(List<IncidentListRow> rows) {
        var incidents = rows.stream().map(IncidentListRow::incident).toList();
        var starts = store.incidentStarts(incidents);
        var related = groups.evidence(incidents);
        return rows.stream().map(row -> {
            var incident = row.incident();
            return incident.view(starts.get(incident.id()), related.getOrDefault(incident.id(), List.of()),
                    row.repairStatus(), null, null);
        }).toList();
    }

    /** Called synchronously inside the monitor completion transaction; failure rolls back the sample and wakeup. */
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void observe(MonitorObservation observation) {
        if (observation.observedAt() == null) return;
        List<Long> plans = store.jdbc.queryForList("""
                SELECT plan_id FROM ai_ops_signal_state WHERE probe_id=? ORDER BY plan_id
                """, Long.class, observation.probeId());
        if (plans.isEmpty()) return;
        var created = contexts.probeCreated(observation.probeId(), observation.probeVersion());
        if (created == null) return;
        Evidence evidence = evidence(observation);
        if (evidence == null) return;
        for (long planId : plans) {
            Signal state = store.optional("""
                    SELECT * FROM ai_ops_signal_state WHERE plan_id=? AND probe_id=? FOR UPDATE
                    """, (rs, n) -> new Signal(rs.getLong("plan_version"), rs.getLong("binding_version"),
                    rs.getObject("probe_version", Long.class), rs.getLong("after_run_id"),
                    rs.getObject("last_run_id", Long.class), time(rs, "last_observed_at"),
                    rs.getObject("incident_id", Long.class)), planId, observation.probeId()).orElseThrow();
            Binding binding = binding(planId, observation);
            if (binding == null || binding.plan().version() != state.planVersion()) continue;
            LocalDateTime joined = null;
            if (binding.agent() != null && "cluster".equals(binding.plan().definition().targetType())) {
                joined = new AiOpsMembership(store.jdbc, binding.plan().definition())
                        .authoritySince(List.of(binding.agent())).get(binding.agent());
                if (joined == null || joined.isAfter(evidence.observedAt())
                        || binding.ruleId() != null && joined.isAfter(created)) continue;
            }
            advance(binding, state, evidence, joined);
        }
    }

    private Binding binding(long planId, MonitorObservation sample) {
        PlanRow plan = store.plan(planId, false);
        if (!plan.enabled() || !targets.actorActive(plan.actorId())) return null;
        if (MonitorObservation.NETWORK_KINDS.contains(sample.kind())) {
            if (!sample.trusted()) return null;
            return contexts.networkBinding(plan, sample.probeId(), sample.probeVersion())
                    .map(link -> new Binding(plan, null, null, link.version(), link.agentId(), link.generation(), true))
                    .orElse(null);
        }
        if (!"SHELL".equals(sample.kind()) || !targets.current(plan.definition(), plan.actorId(),
                sample.agentId(), sample.generation())) return null;
        return store.optional("""
                SELECT i.rule_id,r.related_rule_id,i.rule_version,r.definition_json
                FROM ai_ops_rule_instance i JOIN ai_ops_rule r ON r.id=i.rule_id
                WHERE i.plan_id=? AND i.probe_id=? AND i.agent_id=? AND i.generation=? AND i.status='ACTIVE'
                    AND r.enabled=TRUE AND r.deleted=FALSE AND r.probe_revision=i.rule_version
                """, (rs, n) -> new Binding(plan, rs.getLong(1), rs.getObject(2, Long.class), rs.getLong(3),
                    sample.agentId(), sample.generation(), !AiOpsCollectors.custom(store.read(rs.getString(4), RuleInput.class))),
                planId, sample.probeId(), sample.agentId(), sample.generation())
                .filter(binding -> binding.trusted() == sample.trusted()).orElse(null);
    }

    private Evidence evidence(MonitorObservation sample) {
        var condition = contexts.triggerCondition(sample.kind(), sample.alertJson(), () -> expectedHttpStatus(sample.probeId()));
        if (condition == null) return null;
        var value = sample.metrics().get(condition.metric());
        if (value == null || value.value() == null || !Double.isFinite(value.value())) return null;
        return new Evidence(sample.probeId(), sample.probeVersion(), sample.runId(), sample.kind(), sample.target(),
                sample.agentId(), sample.generation(), sample.observedAt(), condition.metric(), value.value(), value.unit(),
                condition.comparator(), condition.threshold());
    }

    private int expectedHttpStatus(long probeId) {
        return store.optional("SELECT config_json FROM monitor_probe WHERE id=?",
                (rs, n) -> contexts.expectedHttpStatus(rs.getString(1)), probeId).orElse(0);
    }

    private void advance(Binding binding, Signal state, Evidence evidence, LocalDateTime joined) {
        long planId = binding.plan().id();
        if (state.lastRunId() != null && (evidence.runId() <= state.lastRunId()
                || evidence.observedAt().isBefore(state.lastObservedAt()))) return;
        var key = binding.groupKey();
        var group = key == null ? null : groups.lock(key);
        Long previousId = group == null ? state.incidentId() : group.incidentId();
        IncidentRow incident = previousId == null ? null : store.incident(previousId, true).orElse(null);
        if (incident != null && (incident.subscriptionId() != null || incident.planId() != planId
                || incident.actorId() != binding.plan().actorId())) return;
        boolean open = incident != null && "FIRING".equals(incident.status());
        // Do not rearm, recover or append evidence to an old host episode while reconciliation is pending.
        if (incident != null && joined != null && joined.isAfter(incident.startedAt())) {
            if (open) return;
            incident = null;
        }
        boolean wake = binding.plan().wakeEnabled() && evidence.runId() > state.afterRunId();
        // A pause fences wakeups, not recovery or a related signal's contribution to an open fault.
        if (!wake && !open) {
            // The raw sample may be trimmed before resume records its high-water mark.
            if (evidence.runId() > state.afterRunId()) {
                store.jdbc.update("UPDATE ai_ops_signal_state SET after_run_id=? WHERE plan_id=? AND probe_id=?",
                        evidence.runId(), planId, evidence.probeId());
            }
            return;
        }
        if (wake && open && breach(evidence) && incident.probeId() == evidence.probeId()
                && (!Objects.equals(incident.wakeVersion(), binding.plan().wakeVersion())
                    || state.afterRunId() >= incident.latest().runId())
                && incident.bindingVersion() == binding.version() && incident.trigger().probeVersion() == evidence.probeVersion()
                && store.rearm(incident, binding.plan())) {
            store.jdbc.update("""
                    UPDATE ai_ops_incident SET wake_version=?,latest_json=? WHERE id=? AND subscription_id IS NULL
                    """, binding.plan().wakeVersion(), store.json(evidence), incident.id());
        }
        boolean correlated = group != null && (binding.relatedRuleId() != null
                || open && group.correlated() || groups.hasRelatedRules(key));
        Long incidentId = correlated ? advanceGroup(key, group, binding, incident, open, evidence)
                : advanceIndependent(binding, state, incident, evidence, wake, joined);
        if (!correlated && key != null && incidentId != null && !Objects.equals(incidentId, previousId)) {
            groups.pointTo(key, incidentId, false);
        }
        store.jdbc.update("""
                UPDATE ai_ops_signal_state SET binding_version=?,probe_version=?,last_run_id=?,last_observed_at=?,
                    latest_json=?,incident_id=? WHERE plan_id=? AND probe_id=?
                """, binding.version(), evidence.probeVersion(), evidence.runId(), evidence.observedAt(),
                store.json(evidence), incidentId, planId, evidence.probeId());
        if (wake && open && incident.probeId() == evidence.probeId() && incident.agentId() != null
                && Objects.equals(incidentId, incident.id()) && breach(evidence)) {
            AiOpsFollowUps.offer(store, incident, evidence);
        }
    }

    private Long advanceIndependent(Binding binding, Signal state, IncidentRow incident, Evidence evidence, boolean wake,
                                    LocalDateTime joined) {
        boolean sameVersion = state.bindingVersion() == binding.version()
                && Objects.equals(state.probeVersion(), evidence.probeVersion());
        if (!sameVersion && incident != null && "FIRING".equals(incident.status())) {
            store.retire(binding.plan().id(), incident.probeId());
            incident = null;
        }
        boolean firing = breach(evidence);
        Long incidentId = incident == null ? null : incident.id();
        if (wake && firing && (incident == null || !"FIRING".equals(incident.status()))) {
            incidentId = fire(binding, evidence, previousSession(binding, evidence, joined));
        } else if (incident != null && "FIRING".equals(incident.status())) {
            if (!firing) {
                store.jdbc.update("""
                        UPDATE ai_ops_incident SET status='RECOVERED',latest_json=?, recovery_json=?,trend_json=?,
                            updated_at=?,recovered_at=? WHERE id=?
                        """, store.json(evidence), store.json(evidence),
                        store.json(trend(evidence, incident.updatedAt(), incident.startedAt())),
                        evidence.observedAt(), evidence.observedAt(), incident.id());
            } else if (!evidence.observedAt().isBefore(incident.updatedAt().plus(REFRESH))) {
                store.jdbc.update("UPDATE ai_ops_incident SET latest_json=?,trend_json=?,updated_at=? WHERE id=?",
                        store.json(evidence), store.json(trend(evidence, evidence.observedAt().minus(REFRESH), incident.startedAt())),
                        evidence.observedAt(), incident.id());
            }
        }
        return incidentId;
    }

    private Long advanceGroup(AiOpsFaultGroups.Key key, AiOpsFaultGroups.Group group, Binding binding,
                              IncidentRow incident, boolean open, Evidence evidence) {
        boolean firing = breach(evidence);
        if (!open) {
            if (!firing) return incident == null ? null : incident.id();
            String previous = null;
            if (incident != null && "RECOVERED".equals(incident.status())) {
                // A sibling can commit late. A pre-recovery measurement is not a recurrence.
                if (!evidence.observedAt().isAfter(incident.recoveredAt())) return incident.id();
                previous = incident.sessionId();
            }
            long id = fire(binding, evidence, previous);
            groups.firing(id, binding.ruleId(), binding.version(), evidence);
            groups.pointTo(key, id, true);
            return id;
        }
        if (!group.correlated()) {
            // A related rule may be added while the root is already firing.
            groups.firing(incident.id(), incident.ruleId(), incident.bindingVersion(), incident.latest());
            groups.pointTo(key, incident.id(), true);
        }
        boolean recoveredSignal = false;
        if (firing) {
            groups.firing(incident.id(), binding.ruleId(), binding.version(), evidence);
        } else {
            recoveredSignal = groups.recover(incident.id(), binding.ruleId(), binding.version(), evidence);
        }
        boolean primary = incident.probeId() == evidence.probeId()
                && incident.trigger().probeVersion() == evidence.probeVersion()
                && !evidence.observedAt().isBefore(incident.latest().observedAt());
        if (primary && (recoveredSignal || firing && !evidence.observedAt().isBefore(incident.updatedAt().plus(REFRESH)))) {
            store.jdbc.update("UPDATE ai_ops_incident SET latest_json=?,trend_json=?,updated_at=? WHERE id=?",
                    store.json(evidence), store.json(trend(evidence, evidence.observedAt().minus(REFRESH), incident.startedAt())),
                    evidence.observedAt(), incident.id());
        }
        if (recoveredSignal) {
            Evidence confirmed = groups.finalRecovery(incident.id());
            if (confirmed != null) {
                store.jdbc.update("""
                        UPDATE ai_ops_incident SET status='RECOVERED',recovery_json=?,recovered_at=?,
                            updated_at=GREATEST(updated_at,?) WHERE id=?
                        """, store.json(confirmed), confirmed.observedAt(), confirmed.observedAt(), incident.id());
            }
        }
        return incident.id();
    }

    private long fire(Binding binding, Evidence evidence, String previous) {
        var plan = binding.plan();
        String session = newSession(true);
        Trend trend = trend(evidence, evidence.observedAt().minusMinutes(15), evidence.observedAt());
        long incident = store.insert("""
                INSERT INTO ai_ops_incident(plan_id,rule_id,probe_id,probe_version,binding_version,actor_id,target,agent_id,generation,
                    observation_agent_id,observation_generation,status,session_id,previous_session_id,
                    trigger_json,latest_json,trend_json,started_at,updated_at,wake_version)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,'FIRING',?,?,?,?,?,?,?,?)
                """, plan.id(), binding.ruleId(), evidence.probeId(), evidence.probeVersion(), binding.version(), plan.actorId(),
                evidence.target(), binding.agent(), binding.generation(), evidence.observationAgentId(),
                evidence.observationGeneration(), session, previous, store.json(evidence), store.json(evidence),
                store.json(trend), evidence.observedAt(), evidence.observedAt(), plan.wakeVersion());
        store.queue(plan, incident, session, OpsStartOrigin.incident());
        return incident;
    }

    private String previousSession(Binding binding, Evidence evidence, LocalDateTime joined) {
        // Links represent a confirmed recovery and recurrence of the same observed/managed object.
        return store.optional("""
                SELECT session_id,started_at FROM ai_ops_incident
                WHERE subscription_id IS NULL AND plan_id=? AND probe_id=? AND probe_version=?
                    AND binding_version=? AND target=? AND status='RECOVERED'
                    AND COALESCE(agent_id,'')=COALESCE(?,'') AND COALESCE(generation,0)=COALESCE(?,0)
                ORDER BY id DESC LIMIT 1
                """, (rs, n) -> new Previous(rs.getString(1), time(rs, "started_at")),
                binding.plan().id(), evidence.probeId(), evidence.probeVersion(), binding.version(),
                evidence.target(), binding.agent(), binding.generation())
                .filter(previous -> joined == null || !joined.isAfter(previous.startedAt()))
                .map(Previous::session).orElse(null);
    }

    private Trend trend(Evidence evidence, LocalDateTime from, LocalDateTime startedAt) {
        return store.jdbc.queryForObject("""
                SELECT MIN(r.finished_at),COUNT(*),MIN(p.value_double),MAX(p.value_double)
                FROM monitor_probe_run r JOIN monitor_metric_point p ON p.run_id=r.id AND p.probe_id=r.probe_id
                WHERE r.probe_id=? AND r.probe_version=? AND r.trusted=TRUE AND p.metric_key=?
                    AND r.finished_at>=? AND r.finished_at<=? AND r.id<=? AND r.id<>?
                """, (rs, n) -> {
            long count = rs.getLong(2);
            return new Trend(count == 0 ? evidence.observedAt() : rs.getObject(1, LocalDateTime.class),
                    evidence.observedAt(), count + 1,
                    count == 0 ? evidence.value() : Math.min(rs.getDouble(3), evidence.value()),
                    count == 0 ? evidence.value() : Math.max(rs.getDouble(4), evidence.value()),
                    evidence.value(), Duration.between(startedAt, evidence.observedAt()).toSeconds());
        }, evidence.probeId(), evidence.probeVersion(), evidence.metric(), from, evidence.observedAt(),
                evidence.runId(), evidence.runId());
    }

    static boolean breach(Evidence evidence) {
        return breach(evidence.comparator(), evidence.value(), evidence.threshold());
    }

    static boolean breach(String comparator, double value, double threshold) {
        return switch (comparator) {
            case "GT" -> value > threshold;
            case "GTE" -> value >= threshold;
            case "LT" -> value < threshold;
            case "LTE" -> value <= threshold;
            case "EQ" -> Double.compare(value, threshold) == 0;
            case "NE" -> Double.compare(value, threshold) != 0;
            default -> false;
        };
    }
}
