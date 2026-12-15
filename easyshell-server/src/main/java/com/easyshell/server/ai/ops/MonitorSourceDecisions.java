package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.easyshell.server.monitor.service.MonitorReadOnlyProbeScripts;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.easyshell.server.ai.ops.AiOpsModels.*;
import static com.easyshell.server.ai.ops.AiOpsStore.PlanRow;
import static com.easyshell.server.ai.ops.MonitorPassiveSources.Lookup;
import static com.easyshell.server.ai.ops.MonitorSourceMatcher.Probe;
import static com.easyshell.server.ai.ops.MonitorTriggerPolicy.*;

/** A preview carries no authority. Every commit resolves the live plan, identities, source and field again. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class MonitorSourceDecisions {
    private final AiOpsStore store;
    private final AiOpsTargets targets;
    private final AiOpsSessionAccess sessions;
    private final MonitorPassiveSources passive;
    private final MonitorSourceMatcher matcher;
    private final MonitorTriggerPolicy policy;
    private final MonitorSourceSubscriptions subscriptions;

    MonitorSourceDecisions(AiOpsStore store, AiOpsTargets targets, AiOpsSessionAccess sessions,
                           MonitorPassiveSources passive, MonitorTriggerCommands commands) {
        this.store = store;
        this.targets = targets;
        this.sessions = sessions;
        this.passive = passive;
        this.matcher = new MonitorSourceMatcher(store);
        this.policy = new MonitorTriggerPolicy(store, targets);
        this.subscriptions = new MonitorSourceSubscriptions(store, commands, policy);
    }

    public record Input(String requestKey, @ToolParam(required = false) Long probeId,
                        @ToolParam(required = false) Long probeVersion, String targetType, String targetId, String kind,
                        @ToolParam(required = false) String aggregation, int intervalSeconds,
                        @ToolParam(required = false) String unit, @ToolParam(required = false) Integer timeoutSeconds,
                        @ToolParam(required = false) String scriptContent, @ToolParam(required = false) String collector,
                        String name, String metric, String comparator, Double threshold, int consecutive,
                        @ToolParam(required = false) Double recoveryThreshold, int recoveryConsecutive, Boolean enabled,
                        @ToolParam(required = false, description = "Only for explicit latest-valid windows. Seconds per fixed window; intervalSeconds is then the maximum source interval.")
                        Integer windowSeconds) {
        Input(String requestKey, Long probeId, Long probeVersion, String targetType, String targetId, String kind,
              String aggregation, int intervalSeconds, String unit, Integer timeoutSeconds, String scriptContent,
              String collector, String name, String metric, String comparator, Double threshold, int consecutive,
              Double recoveryThreshold, int recoveryConsecutive, Boolean enabled) {
            this(requestKey, probeId, probeVersion, targetType, targetId, kind, aggregation, intervalSeconds, unit,
                    timeoutSeconds, scriptContent, collector, name, metric, comparator, threshold, consecutive,
                    recoveryThreshold, recoveryConsecutive, enabled, null);
        }

        @JsonAnySetter
        public void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("Unsupported source decision field");
        }

        boolean network() { return "network".equals(targetType); }
        boolean passive() { return "HEARTBEAT".equals(kind) || "CLUSTER".equals(kind); }
        boolean selected() { return probeId != null; }

        MonitorTriggerCommands.Input condition(long plan, long version, String key) {
            return new MonitorTriggerCommands.Input(key, version, null, name, metric, comparator, threshold, consecutive,
                    recoveryThreshold, recoveryConsecutive, enabled, List.of(plan), List.of(), null, windowSeconds);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(Long probeId, Long probeVersion, Long triggerId, String agentId, String action, String reason,
                       Integer sourceIntervalSeconds) {}
    public record Result(List<Item> items, int reused, int created, int additionalTasksPerDay) {}

    private record Scope(PlanRow plan, AiOpsSessionAccess.Scope session) {}
    private record Selection(Long id, Long version, boolean created, String blocked) {
        static Selection blocked(String reason) { return new Selection(null, null, false, reason); }
    }
    private record Receipt(String target, long generation, long probe, long revision, long trigger,
                           long subscription, long binding) {}

    public Result preview(long actor, long planId, Input input) {
        return decide(owner(actor, planId), input, null, false);
    }

    public Result apply(long actor, long planId, Input input) {
        return decide(owner(actor, planId), input, null, true);
    }

    public Result search(AiToolContext context, Input input) {
        return decide(configuration(context, input, false), input, context, false);
    }

    public Result subscribe(AiToolContext context, Input input) {
        return decide(configuration(context, input, true), input, context, true);
    }

    private Scope owner(long actor, long id) {
        policy.active(actor);
        var plan = store.findPlan(id, true).filter(row -> row.actorId() == actor && !row.deleted())
                .orElseThrow(() -> new BusinessException(404, "AI_OPS_PLAN_NOT_FOUND"));
        return new Scope(plan, null);
    }

    private Scope configuration(AiToolContext context, Input input, boolean write) {
        if (input == null || context == null || !context.sessionId().startsWith("ops_config_")) throw outside();
        var scope = input.network() ? sessions.requireNetwork(context, write) : sessions.require(context, write);
        if (!scope.configuration() || scope.plan().actorId() != context.userId()
                || !scope.plan().enabled() || scope.draftProbeId() != null
                || store.start(context.sessionId()).filter(row -> row.configurationAllowed(scope.plan())).isEmpty()) {
            throw outside();
        }
        return new Scope(scope.plan(), scope);
    }

    private Result decide(Scope scope, Input in, AiToolContext context, boolean apply) {
        var plan = scope.plan();
        validate(plan, in);
        var expanded = expand(scope, in);
        if (in.selected() && expanded.size() != 1) throw invalid("TARGET");
        String session = context == null ? null : context.sessionId();
        var choices = in.passive() ? passive(plan, in, expanded, apply) : manual(plan, in, expanded);
        // Preview and apply must both follow the lifecycle commands' probe order, not the hosts' display order.
        var locked = new HashMap<Long, Source>();
        choices.values().stream().map(Selection::id).filter(Objects::nonNull).distinct().sorted()
                .forEach(id -> locked.put(id, policy.lock(plan.actorId(), id)));
        var conditions = subscriptions.conditions(plan, locked, in);
        var items = new ArrayList<Item>();
        var receipts = new ArrayList<Receipt>();
        int reused = 0, created = 0, tasks = 0;
        for (var entry : expanded.entrySet()) {
            String target = entry.getKey();
            long generation = entry.getValue();
            String agent = generation == 0 ? null : target;
            var choice = choices.get(target);
            if (choice != null && choice.blocked() != null) {
                if (apply) throw conflict(choice.blocked());
                items.add(new Item(null, null, null, agent, "BLOCKED", choice.blocked(), null));
                continue;
            }
            if (choice == null) {
                if (in.selected()) {
                    if (apply) throw conflict("PROBE_CHANGED");
                    items.add(new Item(null, null, null, agent, "BLOCKED", "PROBE_CHANGED", null));
                } else {
                    items.add(new Item(null, null, null, agent, "TRIAL_REQUIRED",
                            in.network() ? "AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED" : "AI_OPS_RULE_TRIAL_REQUIRED", null));
                    if (!in.network()) tasks += (86400 + in.intervalSeconds() - 1) / in.intervalSeconds();
                }
                continue;
            }
            if (choice.created()) created++;
            else reused++;
            var action = choice.created() ? "CREATE" : "REUSE";
            String reason = !plan.enabled() ? "PLAN_DISABLED" : !plan.wakeEnabled() ? "WAKE_DISABLED"
                    : !in.enabled() ? "TRIGGER_DISABLED" : null;
            if (choice.id() == null) {
                items.add(new Item(null, null, null, agent, action, reason, in.intervalSeconds()));
                continue;
            }
            Source source = locked.get(choice.id());
            if (!source.kind().equals(in.kind()) || !Objects.equals(source.agent(), agent)
                    || !Objects.equals(source.generation(), agent == null ? null : generation)
                    || choice.version() != null && source.version() != choice.version()
                    || in.selected() && source.version() != in.probeVersion()) throw conflict("PROBE_CHANGED");
            if (source.shell() && !in.selected() && in.scriptContent() == null && in.collector() == null) {
                // A metric name alone cannot establish that two scripts have the same semantics.
                if (apply) throw conflict("SOURCE_SELECTION_REQUIRED");
                reason = "SELECT_SOURCE";
            }
            var binding = subscriptions.attach(plan, source, in, session, apply,
                    conditions.getOrDefault(source.id(), List.of()));
            if (binding != null) {
                if (binding.existing()) {
                    action = "SUBSCRIBED";
                    if (plan.enabled() && plan.wakeEnabled()) reason = null;
                }
                if (binding.reason() != null) reason = binding.reason();
                receipts.add(new Receipt(target, generation, source.id(), source.revision(), binding.trigger(),
                        binding.subscription(), binding.revision()));
            }
            items.add(new Item(source.id(), source.version(), binding == null ? null : binding.trigger(), agent,
                    action, reason, source.interval()));
        }
        if (apply) {
            var current = context == null ? owner(plan.actorId(), plan.id()) : configuration(context, in, true);
            if (!expanded.equals(expand(current, in))) throw conflict("TARGET_CHANGED");
            remember(plan, in, session, expanded, receipts);
        }
        return new Result(List.copyOf(items), reused, created, tasks);
    }

    /** The plan mutex serializes retries. A different scope, source, binding or intent rolls back the entire batch. */
    private void remember(PlanRow plan, Input input, String session, Map<String, Long> scope, List<Receipt> receipts) {
        String key = "sources:" + digest(input.requestKey());
        String fingerprint = digest(store.json(List.of(plan.id(), plan.version(), Objects.toString(session, ""),
                input, scope, receipts)));
        store.jdbc.update("""
                INSERT INTO monitor_trigger_request(actor_id,request_key,fingerprint,trigger_id) VALUES(?,?,?,?)
                ON DUPLICATE KEY UPDATE trigger_id=trigger_id
                """, plan.actorId(), key, fingerprint, receipts.isEmpty() ? 0 : receipts.get(0).trigger());
        String saved = store.jdbc.queryForObject("""
                SELECT fingerprint FROM monitor_trigger_request WHERE actor_id=? AND request_key=? FOR UPDATE
                """, String.class, plan.actorId(), key);
        if (!fingerprint.equals(saved)) throw conflict("REQUEST_KEY_CONFLICT");
    }

    private static void validate(PlanRow plan, Input in) {
        if (in == null || in.threshold() == null || in.enabled() == null) throw invalid("CONDITION");
        normalize(in.condition(plan.id(), Objects.requireNonNullElse(in.probeVersion(), 0L), in.requestKey()), true);
        if (in.selected() != (in.probeVersion() != null) || in.selected() && in.probeId() <= 0) throw invalid("VERSION");
        if (in.targetId() == null || in.targetId().isBlank() || in.kind() == null) throw invalid("TARGET");
        if (in.intervalSeconds() < (in.passive() ? 10 : 5) || in.intervalSeconds() > 86400) throw invalid("INTERVAL");
        validateWindow(in.windowSeconds(), in.intervalSeconds());
        if (in.timeoutSeconds() != null && (in.timeoutSeconds() < 1 || in.timeoutSeconds() > 120)) throw invalid("TIMEOUT");
        if (in.unit() != null && in.unit().length() > 32) throw invalid("UNIT");
        if (in.network()) {
            var metrics = AiOpsNativeMonitors.METRICS.get(in.kind());
            if (metrics == null || !metrics.containsKey(in.metric()) || in.aggregation() != null) throw invalid("METRIC");
            if (in.unit() != null && !metrics.get(in.metric()).equals(in.unit())) throw invalid("UNIT");
        } else if ("CLUSTER".equals(in.kind())) {
            if (!"cluster".equals(in.targetType())
                    || !"ANY".equals(in.aggregation()) && !"AVERAGE".equals(in.aggregation())) throw invalid("AGGREGATION");
        } else if (!"SHELL".equals(in.kind()) && !"HEARTBEAT".equals(in.kind())
                || in.aggregation() != null && !"HOST".equals(in.aggregation())) throw invalid("KIND");
        if (in.passive() && (in.unit() != null && !"%".equals(in.unit())
                || in.timeoutSeconds() != null && in.timeoutSeconds() != 1)) throw invalid("METRIC");
        if (!"SHELL".equals(in.kind()) && (in.collector() != null || in.scriptContent() != null)) throw invalid("COLLECTOR");
    }

    private Map<String, Long> expand(Scope scope, Input input) {
        PlanRow plan = scope.plan();
        var session = scope.session();
        String id = input.targetId();
        if (input.network()) {
            var endpoint = AiOpsNetworkEndpoint.parse(id);
            if (!endpoint.value().equals(id) || !endpoint.supports(input.kind())
                    || session != null && !session.networkTargets().contains(id)
                    || !input.selected() && !plan.networkTargets().contains(id)) throw outside();
            return Map.of(endpoint.target(), 0L);
        }
        var hosts = session == null ? targets.generations(plan.definition(), plan.actorId()) : session.hosts();
        if (hosts.isEmpty()) throw outside();
        if ("agent".equals(input.targetType())) {
            if ("*".equals(id)) return new TreeMap<>(hosts);
            if (!hosts.containsKey(id)) throw outside();
            return Map.of(id, hosts.get(id));
        }
        if (!"cluster".equals(input.targetType()) || !"cluster".equals(plan.definition().targetType())
                || !plan.definition().targetIds().contains(id) || session != null && session.bounded()) throw outside();
        long cluster = Long.parseLong(id);
        if ("CLUSTER".equals(input.kind())) {
            if (MonitorPassiveScope.current(store.jdbc, cluster) == null) throw outside();
            return Map.of(id, 0L);
        }
        var members = new TreeMap<String, Long>();
        for (String member : store.jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=?",
                String.class, cluster)) {
            if (hosts.containsKey(member)) members.put(member, hosts.get(member));
        }
        if (members.isEmpty()) throw outside();
        return members;
    }

    private Map<String, Selection> passive(PlanRow plan, Input input, Map<String, Long> expanded, boolean apply) {
        boolean cluster = "CLUSTER".equals(input.kind());
        var requests = expanded.entrySet().stream().map(entry -> new MonitorPassiveSources.Request(
                new MonitorPassiveSources.Input(cluster ? "cluster" : "agent", entry.getKey(), input.metric(),
                        cluster ? input.aggregation() : "HOST", input.intervalSeconds(), input.name()),
                entry.getValue())).toList();
        var result = new HashMap<String, Selection>();
        var lookup = !apply ? Lookup.PREVIEW : input.selected() ? Lookup.PINNED : Lookup.CLAIM;
        if (input.windowSeconds() != null) requests = passive.windowCandidates(plan.actorId(), requests, input.probeId());
        passive.forPlan(plan.actorId(), requests, lookup).forEach((target, slot) -> {
            if (slot.paused()) {
                result.put(target, Selection.blocked("PROBE_PAUSED"));
            } else if (!input.selected() || input.probeId().equals(slot.id())) {
                result.put(target, new Selection(slot.id(), null, slot.created(), null));
            }
        });
        return result;
    }

    private record Shell(String script, String unit) {}

    private static Shell shell(Input in) {
        String script = in.scriptContent();
        if (script != null && (script.isBlank() || script.length() > 65535 || script.indexOf('\0') >= 0)) {
            throw invalid("SCRIPT");
        }
        if (in.collector() == null) {
            return new Shell(script, in.selected() || script == null ? in.unit() : Objects.toString(in.unit(), ""));
        }
        if (!"value".equals(in.metric())) throw invalid("METRIC");
        if (AiOpsCollectors.CUSTOM_SHELL.equals(in.collector())) {
            if (script == null || script.length() > 16384 || MonitorReadOnlyProbeScripts.contains(script)) throw invalid("SCRIPT");
        } else if (script != null) throw invalid("SCRIPT");
        try {
            var rule = new RuleInput(in.name(), in.collector(), in.comparator(), in.threshold(), in.intervalSeconds(),
                    in.timeoutSeconds(), false, null, null, null, script, in.unit());
            String unit = AiOpsCollectors.unit(rule);
            if (in.unit() != null && !unit.equals(in.unit())) throw invalid("UNIT");
            return new Shell(AiOpsCollectors.script(rule), unit);
        } catch (IllegalArgumentException invalidCollector) {
            throw invalid("COLLECTOR");
        }
    }

    private Map<String, Selection> manual(PlanRow plan, Input input, Map<String, Long> expanded) {
        var endpoint = input.network() ? AiOpsNetworkEndpoint.parse(input.targetId()) : null;
        var shell = input.network() ? null : shell(input);
        var rows = matcher.candidates(plan.actorId(), expanded.keySet(), input.kind(), input.intervalSeconds(),
                input.probeId(), input.windowSeconds() != null);
        // An existing legacy consumer owns its signal state. Prefer another eligible measurement if one exists.
        Set<Long> linked = endpoint == null || rows.isEmpty() ? Set.of() : new HashSet<>(store.jdbc.queryForList("""
                SELECT probe_id FROM ai_ops_network_probe WHERE plan_id=? AND linked=TRUE
                """, Long.class, plan.id()));
        if (!linked.isEmpty()) {
            rows = rows.stream().sorted(Comparator.comparing(p -> linked.contains(p.id()))).toList();
        }
        var selected = select(rows, input, expanded, endpoint, shell);
        if (selected.isEmpty()) return selected;
        var ids = selected.values().stream().map(Selection::id).sorted().toList();
        var locked = select(matcher.lock(plan.actorId(), ids), input, expanded, endpoint, shell);
        if (!locked.equals(selected)) throw conflict("PROBE_CHANGED");
        if (endpoint != null && linked.contains(ids.get(0))) {
            return Map.of(endpoint.target(), Selection.blocked("LEGACY_DESTINATION"));
        }
        return locked;
    }

    private static Map<String, Selection> select(List<Probe> candidates, Input input, Map<String, Long> expanded,
                                                 AiOpsNetworkEndpoint endpoint, Shell shell) {
        var result = new HashMap<String, Selection>();
        for (Probe p : candidates) {
            if (!expanded.containsKey(p.target()) || !input.kind().equals(p.kind())
                    || p.interval() > input.intervalSeconds() || p.interval() != input.intervalSeconds() && input.windowSeconds() == null
                    || input.selected() && (p.id() != input.probeId() || p.version() != input.probeVersion())) continue;
            int timeout = Objects.requireNonNullElse(input.timeoutSeconds(), input.selected() ? p.timeout() : 10);
            if (endpoint != null) {
                if (p.timeout() != timeout || !p.network(endpoint, input.selected())) continue;
            } else {
                if (Math.max(5, timeout) != Math.max(5, p.timeout())
                        || !p.shell(p.target(), expanded.get(p.target()), shell.script(), input.collector() != null,
                        input.metric(), shell.unit(), input.selected())) continue;
            }
            result.putIfAbsent(p.target(), new Selection(p.id(), p.version(), false, null));
        }
        return result;
    }

    /** Legacy DTOs describe private probes with trial/history operations. Never spoof one for a subscription. */
    void guardRule(PlanRow plan, AiOpsSessionAccess.Scope session, RuleInput rule) {
        if (!plan.enabled() || rule.relatedRuleId() != null || session != null && !session.configuration()) return;
        var input = new Input("legacy", null, null, "agent", Objects.requireNonNullElse(rule.agentId(), "*"),
                "SHELL", null, rule.intervalSeconds(), AiOpsCollectors.unit(rule), rule.timeoutSeconds(),
                rule.scriptContent(), rule.collector(), rule.name(), "value", rule.comparator(), rule.threshold(),
                1, null, 1, rule.enabled());
        var hosts = session == null ? targets.generations(plan.definition(), plan.actorId()) : session.hosts();
        if (rule.agentId() != null) {
            if (!hosts.containsKey(rule.agentId())) throw conflict("TARGET_CHANGED");
            hosts = Map.of(rule.agentId(), hosts.get(rule.agentId()));
        }
        if (hosts.isEmpty()) return;
        if (!manual(plan, input, hosts).isEmpty()) throw conflict("SOURCE_REUSABLE");
    }

    void guardNative(PlanRow plan, AiOpsSessionAccess.Scope session, NativeMonitorInput definition) {
        if (session != null && !session.configuration()) return;
        var input = new Input("legacy", null, null, "network", definition.target(), definition.kind(), null,
                definition.intervalSeconds(), null, definition.timeoutSeconds(), null, null, definition.name(),
                definition.metric(), definition.comparator(), definition.threshold(), 1, null, 1, false);
        var expanded = expand(new Scope(plan, session), input);
        var choices = manual(plan, input, expanded);
        for (var choice : choices.values()) {
            if (choice.blocked() != null) throw conflict(choice.blocked());
        }
        if (!choices.isEmpty()) throw conflict("SOURCE_REUSABLE");
    }

    private static BusinessException outside() {
        return new BusinessException(403, "AI_OPS_SESSION_SCOPE_UNAVAILABLE");
    }
}
