package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.time.LocalDateTime;
import java.util.*;

import static com.easyshell.server.ai.ops.MonitorProjectionQueries.*;
import static com.easyshell.server.ai.ops.MonitorViews.*;

/** Request-local facts only. Projection never asks the reconciler to create, authorize or update a binding. */
record MonitorRuleProjection(AiOpsStore store, AiOpsIncidentContext context,
                             Map<Long, Plan> plans, Map<String, Host> hosts, Map<String, Cluster> clusters) {
    boolean currentTarget(ProbeSummary probe) {
        return switch (probe.kind()) {
            case "SHELL" -> current(probe.targetAgentId(), probe.targetGeneration());
            case "HEARTBEAT" -> probe.aggregation() != null && current(probe.targetAgentId(), probe.targetGeneration());
            case "CLUSTER" -> probe.aggregation() != null && clusters.containsKey(probe.target())
                    && clusters.get(probe.target()).available();
            default -> probe.targetAgentId() == null && probe.targetGeneration() == null;
        };
    }

    private boolean current(String agent, Long generation) {
        Host host = hosts.get(agent);
        return host != null && Objects.equals(generation, host.generation());
    }

    private String planReason(ProbeSummary probe, Plan plan, String agent, Long generation, LocalDateTime boundAt) {
        String scope = scopeReason(plan, agent, generation, boundAt);
        if (scope != null) return scope;
        if ("CLUSTER".equals(probe.kind())) {
            if (!"cluster".equals(plan.type()) || !plan.targets().contains(probe.target())) return "OUT_OF_SCOPE";
            if (plan.targets().size() > 1 && plan.targets().stream().map(clusters::get).filter(Objects::nonNull)
                    .flatMap(cluster -> cluster.agents().stream()).distinct().limit(AiOpsTargets.MAX_HOSTS + 1L).count()
                    > AiOpsTargets.MAX_HOSTS) return "OUT_OF_SCOPE";
        }
        return plan.choice().wakeEnabled() ? null : "WAKE_PAUSED";
    }

    private String scopeReason(Plan plan, String agent, Long generation, LocalDateTime boundAt) {
        if (!plan.choice().enabled()) return "PLAN_DISABLED";
        if (agent == null && generation == null) return null;
        if (!current(agent, generation)) return "TARGET_CHANGED";
        boolean member = switch (plan.type()) {
            case "agent" -> plan.targets().contains(agent);
            case "cluster" -> continuous(plan, agent, boundAt);
            default -> false;
        };
        return member ? null : "OUT_OF_SCOPE";
    }

    private boolean continuous(Plan plan, String agent, LocalDateTime boundAt) {
        if (plan == null || agent == null || !"cluster".equals(plan.type())) return true;
        Host host = hosts.get(agent);
        return host != null && host.covers(plan.targets(), boundAt);
    }

    private static String effectiveReason(String reason, List<SubscriptionView> subscriptions) {
        if (reason != null) return reason;
        if (subscriptions.isEmpty()) return "NO_DESTINATION";
        return subscriptions.stream().anyMatch(SubscriptionView::eligible) ? null : subscriptions.get(0).reason();
    }

    RuleView trigger(Source source, Trigger trigger, List<Destination> destinations) {
        var p = source.probe();
        String reason = triggerReason(source, trigger);
        boolean editable = !p.managed();
        var subscriptions = new ArrayList<SubscriptionView>();
        for (var sub : destinations) {
            Plan plan = sub.planId() == null ? null : plans.get(sub.planId());
            if (sub.planId() != null && plan == null) continue;
            String blocked = reason;
            if (!sub.enabled()) blocked = "SUBSCRIPTION_DISABLED";
            else if (!trigger.metric().equals(sub.metric())) blocked = "METRIC_NOT_AUTHORIZED";
            else if (blocked == null && (!Objects.equals(p.targetAgentId(), sub.agent())
                    || !Objects.equals(p.targetGeneration(), sub.generation()))) blocked = "TARGET_CHANGED";
            else if (blocked == null && sub.grant() != null && !sub.grant().current(store, plan, p, sub.metric())) {
                blocked = "REVISION_CHANGED";
            } else if (blocked == null && plan != null) {
                blocked = planReason(p, plan, sub.agent(), sub.generation(), sub.boundAt());
            }
            Long incident = sub.incidentId();
            if (incident != null && !continuous(plan, sub.agent(), sub.boundAt())) incident = null;
            subscriptions.add(new SubscriptionView(sub.id(), sub.version(), sub.planId(),
                    plan == null ? null : plan.choice().name(), sub.destination(), sub.enabled(),
                    blocked == null, blocked, incident, editable));
        }
        reason = effectiveReason(reason, subscriptions);
        return new RuleView(trigger.id(), trigger.version(), null, "TRIGGER", trigger.name(), trigger.metric(),
                trigger.unit(), trigger.comparator(), trigger.threshold(), trigger.consecutive(), trigger.recoveryThreshold(),
                trigger.recoveryConsecutive(), trigger.enabled(), trigger.firing(), reason == null, reason,
                trigger.lastFiredAt(), subscriptions, editable, trigger.recovering(), null, trigger.windowSeconds());
    }

    private String triggerReason(Source source, Trigger trigger) {
        var p = source.probe();
        if (!trigger.enabled()) return "RULE_DISABLED";
        if (trigger.revision() != p.collectionRevision()) return "REVISION_CHANGED";
        if (!source.units().containsKey(trigger.metric()) || !Double.isFinite(trigger.threshold())
                || MonitorPassiveContract.passive(p.kind()) && !"%".equals(trigger.unit())
                || !(AiOpsRules.COMPARATORS.contains(trigger.comparator()) || "NE".equals(trigger.comparator()))) {
            return "INVALID_CONDITION";
        }
        return sourceReason(source);
    }

    private String sourceReason(Source source) {
        var p = source.probe();
        if (!p.enabled()) return "PROBE_DISABLED";
        if (p.managed()) return "MANAGED";
        if ("SHADOW".equals(source.mode())) return "SHADOW";
        if (!currentTarget(p)) return "TARGET_CHANGED";
        if ("SHELL".equals(p.kind()) && !source.shellAllowed()) return "SHELL_NOT_AUTHORIZED";
        return null;
    }

    boolean inactive(Source source, List<Link> links, List<Gate> gates) {
        if (!gates.isEmpty() && sourceReason(source) != null) return true;
        for (var gate : gates) {
            if (gate.blocked() || !source.units().containsKey(gate.metric())) return true;
            if (gate.grant() != null && !gate.grant().current(store, plans.get(gate.planId()), source.probe(), gate.metric())) {
                return true;
            }
            if (gate.planId() != null && planReason(source.probe(), plans.get(gate.planId()),
                    gate.agent(), gate.generation(), gate.boundAt()) != null) {
                return true;
            }
        }
        if (!hasLegacy(source, links)) return false;
        var rule = legacy(source, links);
        return !rule.eligible() || rule.subscriptions().stream().anyMatch(sub -> !sub.eligible());
    }

    static boolean hasLegacy(Source source, List<Link> links) {
        return !"ACTIVE".equals(source.mode()) && (!links.isEmpty() || source.alert() != null && !source.alert().isBlank());
    }

    RuleView legacy(Source source, List<Link> links) {
        var p = source.probe();
        Link first = links.isEmpty() ? null : links.get(0);
        String origin = first == null ? "ALERT" : first.ruleId() == null ? "NETWORK" : "HOST";
        boolean enabled = first == null || first.enabled();
        String reason = !enabled ? "RULE_DISABLED" : !p.enabled() ? "PROBE_DISABLED"
                : !currentTarget(p) ? "TARGET_CHANGED" : null;
        // Plan consumers reject non-numeric thresholds and accept NE. Independent applyAlert does the opposite
        // for numeric strings and NE, and never creates an alert from a protocol default.
        boolean explicit = source.alert() != null && !source.alert().isBlank();
        JsonNode alert = explicit ? alert(source.alert()) : MissingNode.getInstance();
        var ai = context.triggerCondition(p.kind(), source.alert(), () -> context.expectedHttpStatus(source.config()));
        String metric = ai == null ? alert.path("metric").asText("") : ai.metric();
        String comparator = ai == null ? alert.path("comparator").asText("GT").toUpperCase(Locale.ROOT) : ai.comparator();
        double threshold = ai == null ? alert.path("threshold").asDouble(Double.NaN) : ai.threshold();
        boolean valid = Double.isFinite(threshold) && !metric.isBlank() && (source.units().containsKey(metric)
                || "SHELL".equals(p.kind()) && !p.managed() && p.resultContractJson() == null);
        if (!valid) reason = "INVALID_CONDITION";
        if (p.managed() && first != null) {
            // A stale collector grant or native owner blocks collection itself. Wake pause and signal
            // freshness apply only to the plan destination, never to independent notifications.
            Plan owner = plans.get(first.planId());
            if ("APPROVAL_REQUIRED".equals(first.reason())) reason = first.reason();
            if (reason == null) reason = collectionReason(source, first, owner);
        }
        var subscriptions = new ArrayList<SubscriptionView>();
        boolean firing = explicit && "FIRING".equals(p.alertState());
        LocalDateTime latest = null;
        for (var link : links) {
            Plan plan = plans.get(link.planId());
            if (plan == null) continue;
            // A network probe can predate its link. An open incident still belongs to the membership
            // at its start; a recovered one must not prevent a new incident after rejoining.
            boolean currentEpisode = link.incidentId() == null || continuous(plan, link.agent(), link.firedAt())
                    && (link.ruleId() == null || continuous(plan, link.agent(), link.probeCreated()));
            String blocked = reason != null ? reason : ai == null ? "INVALID_CONDITION"
                    : linkReason(source, link, plan, currentEpisode);
            subscriptions.add(new SubscriptionView(null, link.bindingVersion(), link.planId(), plan.choice().name(),
                    "PLAN:" + link.planId(), true, blocked == null, blocked, currentEpisode ? link.incidentId() : null, false));
            firing |= link.firing();
            if (link.firedAt() != null && (latest == null || latest.isBefore(link.firedAt()))) latest = link.firedAt();
        }
        if (explicit) {
            String blocked = AiOpsRules.COMPARATORS.contains(comparator) ? reason : "INVALID_CONDITION";
            Set<String> keys = new LinkedHashSet<>();
            keys.add("inapp");
            var channels = alert.path("notifyChannels");
            if (channels.isArray()) for (var channel : channels) {
                String key = ChannelMessageRouter.normalizeChannelKey(channel.asText());
                if (!key.isEmpty()) keys.add(key);
            }
            for (String key : keys) {
                subscriptions.add(new SubscriptionView(null, p.version(), null, null, "NOTIFY:" + key, true,
                        blocked == null, blocked, null, false));
            }
        }
        reason = effectiveReason(reason, subscriptions);
        return new RuleView(null, first == null ? p.version() : first.version(), first == null ? null : first.ruleId(),
                origin, p.name(), metric, source.units().get(metric), Double.isFinite(threshold) ? comparator : "INVALID",
                Double.isFinite(threshold) ? threshold : 0, 1, null, 1, enabled, firing, reason == null, reason, latest,
                subscriptions, false, false, p.id(), null);
    }

    private JsonNode alert(String json) {
        try {
            var node = store.read(json, JsonNode.class);
            if (node != null) return node;
        } catch (IllegalStateException malformed) {
            // Keep the invalid rule visible instead of silently substituting a protocol default.
        }
        return MissingNode.getInstance();
    }

    private String linkReason(Source source, Link link, Plan plan, boolean currentEpisode) {
        String blocked = collectionReason(source, link, plan);
        if (blocked != null) return blocked;
        if (link.firing() && !currentEpisode) return "OUT_OF_SCOPE";
        if (!plan.choice().wakeEnabled()) return "WAKE_PAUSED";
        return Objects.equals(link.signalVersion(), plan.version()) ? null : "SIGNAL_STALE";
    }

    private String collectionReason(Source source, Link link, Plan plan) {
        var p = source.probe();
        if (link.reason() != null) return link.reason();
        String blocked = scopeReason(plan, link.agent(), link.generation(),
                link.ruleId() == null ? LocalDateTime.MAX : link.probeCreated());
        if (blocked != null) return blocked;
        if (link.ruleId() != null) {
            return "SHELL".equals(p.kind()) && p.managed() && Objects.equals(p.targetAgentId(), link.agent())
                    && Objects.equals(p.targetGeneration(), link.generation()) ? null : "TARGET_CHANGED";
        }
        if (!AiOpsNativeMonitors.METRICS.containsKey(p.kind())) return "INVALID_CONDITION";
        if (link.endpoint() != null && !plan.endpoints().contains(link.endpoint())) return "OUT_OF_SCOPE";
        if (link.owned() && !nativeScope(source, link.endpoint())) return "OUT_OF_SCOPE";
        return null;
    }

    private boolean nativeScope(Source source, String endpoint) {
        try {
            var selected = AiOpsNetworkEndpoint.parse(endpoint);
            if (!selected.supports(source.probe().kind()) || !selected.target().equals(source.probe().target())) return false;
            JsonNode config = store.read(source.config(), JsonNode.class);
            if (config != null && !config.isObject()) return false;
            if (selected.port() == null) return config == null || config.isEmpty();
            return config != null && config.size() == 1 && config.path("port").isIntegralNumber()
                    && config.path("port").canConvertToInt() && selected.port() == config.path("port").intValue();
        } catch (BusinessException | IllegalStateException invalid) {
            return false;
        }
    }
}
