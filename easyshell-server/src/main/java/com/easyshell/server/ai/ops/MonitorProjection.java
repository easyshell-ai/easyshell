package com.easyshell.server.ai.ops;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.model.MonitorProbe;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.easyshell.server.ai.ops.MonitorProjectionQueries.*;
import static com.easyshell.server.ai.ops.MonitorViews.*;

/** One read snapshot for the owner check, parent page and child projections. */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
class MonitorProjection {
    static final int PREVIEW = 50;
    private final MonitorProjectionQueries queries;
    private final AiOpsStore store;
    private final AiOpsIncidentContext context;

    record Filter(String q, String kind, String status, String rules, Long planId, Long probeId,
                  Long triggerId, Long subscriptionId) {}

    public Page page(long actor, int page, int size, Filter filter) {
        return page(actor, page, size, filter, Map.of());
    }

    public Page page(long actor, int page, int size, Filter filter, Map<String, String> params) {
        var scope = queries.pageScope(actor, filter, params);
        var summary = queries.summary(actor);
        var plans = queries.plans(actor);
        if ("inactive".equalsIgnoreCase(Objects.toString(filter.rules(), "").strip())) {
            scope = inactive(actor, scope, plans);
        }
        long total = queries.count(scope, summary);
        size = Math.max(1, Math.min(100, size));
        page = currentPage(page, size, total);
        var rows = total == 0 ? List.<Row>of() : rows(actor, scope, plans, size, (page - 1L) * size);
        return new Page(rows, total, page, size, summary, plans.values().stream().map(Plan::choice).toList());
    }

    public MonitorProbe detail(long actor, long id) {
        return queries.detail(actor, id);
    }

    public PlanTriggers plan(long actor, long id) {
        var plans = queries.plans(actor);
        Plan plan = plans.get(id);
        if (plan == null) throw new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND");
        var scope = queries.scope(actor, new Filter(null, null, null, null, id, null, null, null));
        return new PlanTriggers(plan.choice(), rows(actor, scope, plans, 0, 0));
    }

    public Children children(long actor, long id, int page, int size) {
        var scope = queries.scope(actor, new Filter(null, null, null, null, null, id, null, null));
        var sources = queries.sources(scope, 1, 0);
        if (sources.isEmpty()) throw notFound();
        var ids = List.of(id);
        var links = queries.links(actor, ids);
        int legacy = MonitorRuleProjection.hasLegacy(sources.get(0), links.getOrDefault(id, List.of())) ? 1 : 0;
        long total = legacy + queries.triggerCounts(actor, ids).getOrDefault(id, 0L);
        size = Math.max(1, Math.min(100, size));
        page = currentPage(page, size, total);
        long offset = (page - 1L) * size;
        int limit = offset == 0 ? size - legacy : size;
        var triggers = limit == 0 || total == legacy ? List.<Trigger>of()
                : queries.triggers(scope, ids, limit, Math.max(0, offset - legacy));
        var batch = batch(actor, sources, queries.plans(actor), links, triggers);
        return new Children(batch.rules(sources.get(0), offset == 0, size), total, page, size);
    }

    private static int currentPage(int page, int size, long total) {
        return (int) Math.max(1, Math.min(page, (total + size - 1) / size));
    }

    static BusinessException notFound() {
        return new BusinessException(404, "MONITOR_PROBE_NOT_FOUND");
    }

    private List<Row> rows(long actor, Scope scope, Map<Long, Plan> plans, int limit, long offset) {
        var sources = queries.sources(scope, limit, offset);
        if (sources.isEmpty()) return List.of();
        var ids = sources.stream().map(source -> source.probe().id()).toList();
        var counts = queries.triggerCounts(actor, ids);
        var links = queries.links(actor, ids);
        var triggers = counts.isEmpty() ? List.<Trigger>of() : queries.triggers(scope, ids, 0, 0);
        var planIds = counts.isEmpty() ? new HashMap<Long, Set<Long>>() : queries.triggerPlans(actor, ids);
        var batch = batch(actor, sources, plans, links, triggers);
        var rules = new HashMap<Long, List<RuleView>>();
        for (var source : sources) rules.put(source.probe().id(), batch.rules(source, true, PREVIEW));
        var trends = queries.trends(sources, rules);
        var rows = new ArrayList<Row>();
        for (var source : sources) {
            var p = source.probe();
            long id = p.id();
            var legacy = links.getOrDefault(id, List.of());
            var distinctPlans = planIds.getOrDefault(id, new HashSet<>());
            legacy.forEach(link -> distinctPlans.add(link.planId()));
            long count = counts.getOrDefault(id, 0L) + (MonitorRuleProjection.hasLegacy(source, legacy) ? 1 : 0);
            var points = new ArrayList<TrendBucket>();
            var readings = new LinkedHashMap<String, TrendBucket>();
            for (var point : trends.getOrDefault(id, List.of())) {
                if (source.primary().equals(point.metricKey())) points.add(point);
                else readings.put(point.metricKey(), point);
            }
            var sample = source.sample();
            boolean activeKind = !MonitorPassiveContract.passive(p.kind());
            boolean current = batch.projection().currentTarget(p);
            boolean writable = !p.managed() && current && !"SHADOW".equals(source.mode());
            var window = source.coverage();
            var host = p.targetAgentId() != null && p.targetAgentId().equals(p.target())
                    ? batch.projection().hosts().get(p.targetAgentId()) : null;
            String targetName = host != null && p.targetGeneration() != null && p.targetGeneration() == host.generation()
                    ? host.hostname() : null;
            rows.add(new Row(p, points, rules.get(id), count, distinctPlans.size(),
                    source.status(), targetName, "FIRING".equals(source.status()), source.shellAllowed(),
                    sample == null ? null : sample.at(), activeKind && sample != null && sample.trusted(),
                    !p.managed() && activeKind, writable && activeKind, !p.managed(), writable,
                    window == null ? null : window.expected(), window == null ? null : window.covered(),
                    List.copyOf(readings.values())));
        }
        return rows;
    }

    private Batch batch(long actor, List<Source> sources, Map<Long, Plan> plans, Map<Long, List<Link>> links,
                        List<Trigger> triggers) {
        var agents = new HashSet<String>();
        var clusters = new HashSet<String>();
        sources.forEach(s -> agents.add(s.probe().targetAgentId()));
        sources.stream().map(Source::probe).filter(p -> "CLUSTER".equals(p.kind())).forEach(p -> clusters.add(p.target()));
        links.values().forEach(list -> list.forEach(link -> agents.add(link.agent())));
        var byProbe = new HashMap<Long, List<Trigger>>();
        triggers.forEach(t -> byProbe.computeIfAbsent(t.probeId(), k -> new ArrayList<>()).add(t));
        var destinations = queries.destinations(actor, triggers);
        destinations.values().forEach(list -> list.forEach(sub -> agents.add(sub.agent())));
        agents.remove(null);
        var projection = new MonitorRuleProjection(store, context, plans, queries.hosts(agents),
                queries.clusters(clusters, plans.values()));
        return new Batch(projection, links, byProbe, destinations);
    }

    private record Batch(MonitorRuleProjection projection, Map<Long, List<Link>> links,
                         Map<Long, List<Trigger>> triggers, Map<Long, List<Destination>> destinations) {
        List<RuleView> rules(Source source, boolean includeLegacy, int limit) {
            long id = source.probe().id();
            var legacy = links.getOrDefault(id, List.of());
            var rules = new ArrayList<RuleView>();
            if (includeLegacy && MonitorRuleProjection.hasLegacy(source, legacy)) {
                rules.add(projection.legacy(source, legacy));
            }
            for (var trigger : triggers.getOrDefault(id, List.of())) {
                if (rules.size() == limit) break;
                rules.add(projection.trigger(source, trigger, destinations.getOrDefault(trigger.id(), List.of())));
            }
            return rules;
        }
    }

    private Scope inactive(long actor, Scope scope, Map<Long, Plan> plans) {
        // A legacy condition and plan membership are JSON, with differing alert and AI semantics. Check these
        // before pagination, never against just the first 50 children or the current page.
        var agents = new HashSet<String>();
        var clusters = new HashSet<String>();
        var ids = queries.candidateIds(scope, agents, clusters);
        if (ids.isEmpty()) return scope;
        var links = queries.links(actor, ids);
        var gates = queries.gates(actor, ids);
        links.values().forEach(list -> list.forEach(link -> agents.add(link.agent())));
        gates.values().forEach(list -> list.forEach(gate -> agents.add(gate.agent())));
        agents.remove(null);
        var projection = new MonitorRuleProjection(store, context, plans, queries.hosts(agents),
                queries.clusters(clusters, plans.values()));
        return queries.matchingGates(scope, ids, source -> {
            long id = source.probe().id();
            return projection.inactive(source, links.getOrDefault(id, List.of()), gates.getOrDefault(id, List.of()));
        });
    }
}
