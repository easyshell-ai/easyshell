package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.monitor.service.MonitorPassiveMembership;
import com.easyshell.server.monitor.service.MonitorPassiveScope;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.ops.MonitorTriggerCommands.Input;

/** The manual command surface can bind a declared reading, never a managed collector grant. */
record MonitorTriggerPolicy(AiOpsStore store, AiOpsTargets targets) {
    private static final Set<String> COMPARATORS = Set.of("GT", "GTE", "EQ", "LT", "LTE", "NE");
    private static final Pattern CHANNEL = Pattern.compile("[a-z0-9][a-z0-9._-]{0,92}");

    record Source(long id, long version, long revision, String kind, String agent, Long generation,
                  String contract, String alert, String mode, Long consent, MonitorPassiveContract passive, int interval) {
        boolean shell() { return "SHELL".equals(kind); }
        boolean allowed() { return !shell() || Objects.equals(revision, consent); }
    }

    void active(long actor) {
        if (actor <= 0 || !targets.actorActive(actor)) throw new BusinessException(403, "ACCESS_DENIED");
    }

    Source lock(long actor, long id) {
        return store.optional("""
                SELECT version,collection_revision,kind,target_agent_id,target_generation,result_contract_json,
                    alert_json,trigger_mode,consume_shell_version,target,config_json,interval_seconds,
                    script_content IS NULL AS script_free
                FROM monitor_probe WHERE id=? AND created_by=? AND managed=FALSE AND retired_at IS NULL FOR UPDATE
                """, (rs, n) -> new Source(id, rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getObject(5, Long.class), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getObject(9, Long.class), MonitorPassiveContract.read(store, rs), rs.getInt("interval_seconds")), id, actor)
                .orElseThrow(MonitorProjection::notFound);
    }

    MonitorPassiveMembership current(Source source) {
        if ("SHADOW".equals(source.mode())) throw conflict("SHADOW");
        if (MonitorPassiveContract.passive(source.kind())) {
            if (source.passive() == null) throw invalid("CONTRACT");
            var members = source.passive().membership(store);
            if (members.expected() > MonitorPassiveScope.MAX_MEMBERS) {
                throw BusinessException.coded(409, "AI_OPS_TARGET_LIMIT");
            }
            if (members.scope() == null || members.generations().isEmpty()) throw conflict("TARGET_CHANGED");
            return members;
        }
        if (source.agent() == null && source.generation() == null
                && AiOpsNativeMonitors.METRICS.containsKey(source.kind())) return null;
        if (!source.shell() || source.agent() == null
                || source.generation() == null || source.generation() <= 0
                || !store.optional("""
                    SELECT h.agent_id,a.id FROM host_identity h JOIN agent a ON a.id=h.agent_id
                    WHERE h.agent_id=? AND h.active=1 AND h.generation=?
                    """, (rs, n) -> source.agent().equals(rs.getString(1)) && source.agent().equals(rs.getString(2)),
                    source.agent(), source.generation()).orElse(false)) {
            throw conflict("TARGET_CHANGED");
        }
        return null;
    }

    static boolean includesCluster(AiOpsModels.PlanInput plan, String target) {
        return "cluster".equals(plan.targetType()) && plan.targetIds() != null && plan.targetIds().contains(target);
    }

    void inScope(Source source, AiOpsStore.PlanRow plan) {
        if ("CLUSTER".equals(source.kind())) {
            if (source.passive() == null || !includesCluster(plan.definition(), source.passive().target())) {
                throw conflict("TARGET_OUT_OF_SCOPE");
            }
            // A valid individual source can still push the union of a multi-cluster plan over its limit.
            if (plan.definition().targetIds().size() > 1) targets.generations(plan.definition(), plan.actorId());
        }
        if (source.agent() != null && !targets.current(plan.definition(), plan.actorId(), source.agent(), source.generation())) {
            throw conflict("TARGET_OUT_OF_SCOPE");
        }
    }

    void inScope(Source source, AiOpsStore.PlanRow plan, LocalDateTime boundAt) {
        inScope(source, plan);
        if (source.agent() != null && !new AiOpsMembership(store.jdbc, plan.definition()).covers(source.agent(), boundAt)) {
            throw conflict("TARGET_OUT_OF_SCOPE");
        }
    }

    String unit(Source source, String metric) {
        if (MonitorPassiveContract.passive(source.kind())) {
            if (source.passive() == null || !source.passive().metric().equals(metric)) throw invalid("METRIC");
            return "%";
        }
        var nativeMetrics = AiOpsNativeMonitors.METRICS.get(source.kind());
        if (nativeMetrics != null) {
            String unit = nativeMetrics.get(metric);
            if (unit == null) throw invalid("METRIC");
            return unit;
        }
        var contract = parse(source.contract());
        if (contract == null || contract.isObject() && !contract.has("metrics")) {
            if (source.shell() && "value".equals(metric)) return "";
            throw invalid("METRIC");
        }
        var fields = contract.path("metrics");
        if (!fields.isArray()) throw invalid("METRIC");
        if (fields.isEmpty() && source.shell() && "value".equals(metric)) return "";
        String unit = null;
        for (var field : fields) {
            if (!metric.equals(field.path("key").textValue())) continue;
            if (unit != null || field.has("unit") && !field.path("unit").isTextual()) throw invalid("METRIC");
            unit = field.path("unit").asText("");
        }
        if (unit == null || unit.length() > 32) throw invalid("METRIC");
        return unit;
    }

    void distinctFromLegacy(Source source, Set<String> destinations) {
        if ("ACTIVE".equals(source.mode())) return;
        List<Long> linked = store.jdbc.queryForList("""
                SELECT plan_id FROM ai_ops_network_probe WHERE probe_id=? AND linked=TRUE
                UNION SELECT plan_id FROM ai_ops_rule_instance WHERE probe_id=? AND status<>'RETIRED'
                """, Long.class, source.id(), source.id());
        if (linked.stream().anyMatch(id -> destinations.contains("PLAN:" + id))
                || !Collections.disjoint(notifications(source.alert()), destinations)) {
            throw conflict("LEGACY_DESTINATION");
        }
    }

    Set<String> notifications(String alert) {
        if (alert == null || alert.isBlank()) return Set.of();
        var keys = new HashSet<String>();
        keys.add("NOTIFY:inapp");
        var node = parse(alert);
        if (node == null) throw invalid("ALERT");
        var channels = node.path("notifyChannels");
        if (channels.isArray()) for (var channel : channels) {
            keys.add("NOTIFY:" + ChannelMessageRouter.normalizeChannelKey(channel.asText()));
        }
        return keys;
    }

    static boolean validNotification(String key) {
        if (!key.startsWith("NOTIFY:")) return false;
        String channel = key.substring("NOTIFY:".length());
        return CHANNEL.matcher(channel).matches() && channel.equals(ChannelMessageRouter.normalizeChannelKey(channel));
    }

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return store.read(json, JsonNode.class);
        } catch (IllegalStateException malformed) {
            throw invalid("CONTRACT");
        }
    }

    static Input normalize(Input input, boolean create) {
        if (input == null || input.requestKey() == null || input.requestKey().isBlank()
                || input.requestKey().length() > 96) throw invalid("REQUEST_KEY");
        if (input.probeVersion() < 0 || create != (input.version() == null)) throw invalid("VERSION");
        if (input.name() == null || input.name().isBlank() || input.name().length() > 128) throw invalid("NAME");
        if (input.metric() == null || input.metric().isBlank() || input.metric().length() > 64) throw invalid("METRIC");
        if (input.comparator() == null || !COMPARATORS.contains(input.comparator())
                || !Double.isFinite(input.threshold()) || input.consecutive() < 1 || input.recoveryConsecutive() < 1
                || !validRecovery(input)) {
            throw invalid("CONDITION");
        }
        if (input.planIds() == null || input.notifyChannels() == null || input.planIds().size() > 50
                || input.notifyChannels().size() > 20 || input.planIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw invalid("DESTINATIONS");
        }
        var plans = input.planIds().stream().distinct().sorted().toList();
        var channels = input.notifyChannels().stream().map(ChannelMessageRouter::normalizeChannelKey)
                .distinct().sorted().toList();
        if (plans.isEmpty() && channels.isEmpty() || channels.stream().anyMatch(key -> !CHANNEL.matcher(key).matches())) {
            throw invalid("DESTINATIONS");
        }
        return new Input(input.requestKey().strip(), input.probeVersion(), input.version(), input.name().strip(),
                input.metric(), input.comparator(), input.threshold(), input.consecutive(), input.recoveryThreshold(),
                input.recoveryConsecutive(), input.enabled(), plans, channels, input.allowShell(), input.windowSeconds());
    }

    static void validateWindow(Integer seconds, int interval) {
        if (seconds != null && (seconds < interval || seconds > 86400)) throw invalid("INTERVAL");
    }

    private static boolean validRecovery(Input input) {
        Double recovery = input.recoveryThreshold();
        return recovery == null || Double.isFinite(recovery) && switch (input.comparator()) {
            case "GT", "GTE" -> recovery <= input.threshold();
            case "LT", "LTE" -> recovery >= input.threshold();
            default -> recovery == input.threshold();
        };
    }

    static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static BusinessException conflict(String reason) {
        return new BusinessException(409, "MONITOR_" + reason);
    }

    static BusinessException invalid(String field) {
        return BusinessException.coded(400, "MONITOR_" + field + "_INVALID");
    }
}
