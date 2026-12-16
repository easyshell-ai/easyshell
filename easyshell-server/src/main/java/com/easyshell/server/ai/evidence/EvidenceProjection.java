package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.orchestrator.OrchestratorRequest;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.scope.ResourceScopes;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Allowlist only. Titles are resolved at display time, bodies and tool inputs are never copied. */
final class EvidenceProjection {
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final SensitiveDataFilter REDACTION = new SensitiveDataFilter();
    private static final int TARGET_LIMIT = 3;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final String CODE = "[A-Z][A-Z0-9_]{0,63}";
    private static final String ID = "[a-zA-Z0-9_.:-]{1,128}";
    private static final String TIME = "[0-9T:.+Z-]{10,40}";
    private static final String EXTERNAL_REF = "external:[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,127}";
    private static final String SELECTION = "[a-zA-Z0-9_.-]{1,64}:[1-9][0-9]{0,18}";
    private static final Set<String> SITE_FIELDS = Set.of("queryRef", "asOf", "scope", "domain", "basis", "zone",
            "from", "toExclusive", "periodKind", "operatorFilter", "operatorId", "host", "generation", "planId",
            "probeId", "statusFilter", "counts", "coverage", "missing", "items", "nextCursor", "hasMore",
            "operationTargets", "operationTargetCount");

    private EvidenceProjection() {}

    /** ACTION has no stored JSON form. Only an independently verified admission can supply a link. */
    static ObjectNode scanAction(Long id, HostSecurityScanStatus status, boolean owner) {
        var card = JSON.objectNode().put("domain", "SECURITY_SCAN");
        if (id == null || id <= 0 || status == null) {
            return card.put("status", "UNKNOWN").put("coverage", "PARTIAL").put("canStop", false);
        }
        return card.put("status", status.name()).put("ref", "security_scan:" + id)
                .put("coverage", "COMPLETE").put("canStop", owner && !status.terminal());
    }

    static ObjectNode snapshot(JsonNode data, String kind, OrchestratorRequest request) {
        var card = project(data, kind, request.getSelectedKnowledgeBaseId(), request.getConnectorId(), true);
        var context = request.getToolContext();
        if (targetLabels(kind, card) && context != null && context.userId().equals(request.getUserId())
                && context.sessionId().equals(request.getSessionId()) && ResourceScopes.isBound(context.scope())) {
            // Show only the submitted selection. Parent proofs and the query's focus can both be broader.
            var hosts = ResourceScopes.selectedHosts(context.scope());
            var targets = JSON.arrayNode();
            for (var host : hosts.subList(0, Math.min(TARGET_LIMIT, hosts.size()))) {
                targets.addObject().put("hostId", host.hostId()).put("generation", host.generation());
            }
            operationTargets(card, targets, JSON.numberNode(hosts.size()));
        }
        return card;
    }

    /** Apply the same allowlist to old rows before resolving any references for the viewer. */
    static ObjectNode stored(JsonNode data, String kind, boolean sameActor) {
        var card = project(data, kind, null, null, sameActor);
        if (targetLabels(kind, card)) {
            operationTargets(card, data.path("operationTargets"), data.path("operationTargetCount"));
        }
        return card;
    }

    private static boolean targetLabels(String kind, ObjectNode card) {
        return "DETAIL".equals(kind) && card.has("ref") || "SITE".equals(kind) && !unavailable(card);
    }

    /** Display metadata only. Reject the entire preview if it cannot represent the stated selection. */
    private static void operationTargets(ObjectNode card, JsonNode targets, JsonNode count) {
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.intValue() <= 0
                || targets.size() != Math.min(TARGET_LIMIT, count.intValue()) || !validHosts(targets, "hostId")) return;
        card.set("operationTargets", targets);
        card.put("operationTargetCount", count.intValue());
    }

    private static boolean validHosts(JsonNode targets, String idField) {
        if (!targets.isArray()) return false;
        var ids = new HashSet<String>();
        for (var target : targets) {
            String host = target.path(idField).textValue();
            var generation = target.path("generation");
            if (!target.isObject() || target.size() != 2 || !safeHost(host, 64) || !ids.add(host)
                    || !positive(generation) || generation.longValue() > MAX_SAFE_INTEGER) return false;
        }
        return true;
    }

    /** These are choices for disambiguation, never a resolved host, result page or operation selection. */
    private static void hostCandidates(ObjectNode card, JsonNode data) {
        if (!"AMBIGUOUS_HOST".equals(card.at("/missing/total").textValue())) return;
        card.remove("host");
        if (!"OPS_INCIDENT".equals(card.path("domain").textValue())
                || !"PARTIAL".equals(card.path("coverage").textValue()) || data.has("status")
                || data.has("scope") && !"SITE".equals(card.path("scope").textValue())) return;
        var candidates = data.path("hostCandidates");
        if (candidates.size() >= 2 && candidates.size() <= 10 && validHosts(candidates, "id")) {
            card.set("hostCandidates", candidates);
        }
    }

    /** UNAVAILABLE describes the measurement here. The record still needs the viewer's batch title check. */
    private static boolean missingMetricValue(JsonNode data) {
        return "UNAVAILABLE".equals(data.path("status").textValue())
                && "PARTIAL".equals(data.path("coverage").textValue())
                && "MONITOR_METRIC".equals(data.path("domain").textValue())
                && data.path("ref").asText("").matches("monitor_metric:[1-9][0-9]{0,18}");
    }

    private static boolean safeHost(String id, int limit) {
        return id != null && id.length() <= limit && id.matches("[\\p{L}\\p{N}._-]+")
                && !REDACTION.isSensitiveField(id) && id.equals(REDACTION.filter(id));
    }

    private static boolean positive(JsonNode number) {
        return number.isIntegralNumber() && number.canConvertToLong() && number.longValue() > 0;
    }

    private static boolean unavailable(ObjectNode card) {
        if ("UNAVAILABLE".equals(card.path("coverage").textValue())) return true;
        switch (card.path("status").asText()) {
            case "UNAVAILABLE", "REFERENCE_UNAVAILABLE", "RESTRICTED", "INVALID_QUERY", "SPECIFY_HOST_OR_SITE" -> {
                return true;
            }
        }
        for (var reason : card.path("missing")) {
            switch (reason.asText()) {
                case "AMBIGUOUS_HOST", "HOST_NOT_RESOLVED", "QUERY_TIMEOUT" -> { return true; }
            }
        }
        return false;
    }

    private static ObjectNode project(JsonNode data, String kind, String baseId, String connectorId,
                                      boolean allowExternal) {
        var card = JSON.objectNode();
        text(card, data, "coverage", CODE);
        text(card, data, "status", CODE);
        switch (kind) {
            case "SITE" -> {
                text(card, data, "queryRef", ID);
                text(card, data, "basis", CODE);
                text(card, data, "scope", CODE);
                text(card, data, "domain", CODE);
                text(card, data, "zone", "[A-Za-z0-9_+/:-]{1,64}");
                String host = data.path("host").textValue();
                if (safeHost(host, 128)) card.put("host", host);
                for (String key : List.of("from", "toExclusive", "asOf")) text(card, data, key, TIME);
                if (data.path("missing").isObject()) {
                    var missing = card.putObject("missing");
                    data.path("missing").fieldNames().forEachRemaining(key -> {
                        if (key.matches("[A-Za-z][A-Za-z0-9_]{0,80}")) text(missing, data.path("missing"), key, CODE);
                    });
                }
                var items = card.putArray("items");
                if (unavailable(card)) {
                    hostCandidates(card, data);
                    break;
                }
                if (data.has("items") && (!data.get("items").isArray() || data.get("items").size() > 50)) {
                    card.put("coverage", "PARTIAL");
                    break;
                }
                queryFilters(card, data);
                if (data.hasNonNull("nextCursor") || data.path("hasMore").booleanValue()) card.put("hasMore", true);
                if (data.path("counts").isObject()) {
                    var counts = card.putObject("counts");
                    data.path("counts").fields().forEachRemaining(entry -> {
                        var value = entry.getValue();
                        if (entry.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,80}")
                                && (value.isIntegralNumber() || value.isNull())) counts.set(entry.getKey(), value);
                    });
                }
                for (var row : data.path("items")) {
                    site(items.addObject(), row);
                }
            }
            case "DETAIL" -> {
                if ("AMBIGUOUS_REFERENCE".equals(card.path("status").asText())) {
                    if (data.path("ordinal").isInt() && data.path("ordinal").asInt() > 0) {
                        card.set("ordinal", data.get("ordinal"));
                    }
                } else if (!unavailable(card) || missingMetricValue(data)) {
                    site(card, data);
                    String host = data.path("hostId").textValue();
                    if (card.has("ref") && safeHost(host, 64)) card.put("hostId", host);
                }
            }
            case "KNOWLEDGE" -> {
                text(card, data, "reason", CODE);
                for (var source : data.path("sources")) {
                    if (!"external".equals(source.path("source").textValue()) || !source.hasNonNull("reason")) continue;
                    var summary = card.putArray("sources").addObject().put("source", "external");
                    for (var key : List.of("status", "coverage", "reason")) text(summary, source, key, CODE);
                    if (!card.has("reason") && summary.has("reason")) card.set("reason", summary.get("reason"));
                    break;
                }
                var items = card.putArray("items");
                if (data.has("status") && !"HIT".equals(card.path("status").textValue())
                        || "UNAVAILABLE".equals(card.path("coverage").textValue())) break;
                for (var row : data.isArray() ? data : data.path("items")) {
                    if (items.size() == 10) break;
                    block(items.addObject(), row, baseId, connectorId, allowExternal);
                }
            }
            case "BLOCK" -> {
                text(card, data, "reason", CODE);
                block(card, data, baseId, connectorId, allowExternal);
            }
            case "TRACE" -> {
                card.put("iteration", data.path("iteration").asInt());
                for (String metric : List.of("elapsedMs", "schemaBytes")) {
                    var value = data.path(metric);
                    if (value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0) {
                        card.put(metric, value.asLong());
                    }
                }
                for (String key : List.of("provided", "called")) {
                    var names = card.putArray(key);
                    for (var name : data.path(key)) {
                        if (names.size() == 256) break;
                        if (name.isTextual() && name.asText().matches("[a-zA-Z0-9_-]{1,128}")) names.add(name.asText());
                    }
                }
                if (data.path("reasons").isObject()) {
                    var reasons = card.putObject("reasons");
                    for (var name : card.path("provided")) {
                        text(reasons, data.path("reasons"), name.asText(),
                                "core|registered|rebound|discovered|selected|question|related|suggested|static|all");
                    }
                }
            }
            default -> throw new IllegalArgumentException("Unsupported evidence kind");
        }
        return card;
    }

    private static void queryFilters(ObjectNode card, JsonNode data) {
        // Omit periodKind if an old or malformed filter would disappear on a fresh search.
        for (var keys = data.fieldNames(); keys.hasNext();) {
            if (!SITE_FIELDS.contains(keys.next())) return;
        }
        for (var key : List.of("host", "asOf", "from", "toExclusive")) {
            if (data.has(key) && !card.has(key)) return;
        }
        if (data.has("missing") && (!data.get("missing").isObject()
                || data.get("missing").size() != card.path("missing").size())) return;
        if (data.has("scope") && !"SITE".equals(card.path("scope").textValue())) return;
        text(card, data, "operatorFilter", "ALL|ME|SPECIFIC");
        text(card, data, "statusFilter", CODE);
        if (data.has("statusFilter") && !card.has("statusFilter")) return;
        for (String key : List.of("generation", "planId", "probeId", "operatorId")) {
            if (!data.has(key)) continue;
            var id = data.get(key);
            if (!positive(id)) return;
            card.put(key, id.longValue());
        }
        text(card, data, "periodKind", "CURRENT|TODAY|YESTERDAY|DATE|RANGE|LAST_24_HOURS");
    }

    private static void site(ObjectNode card, JsonNode row) {
        text(card, row, "ref", "[a-z][a-z0-9_-]{0,31}:[a-zA-Z0-9._~-]{1,128}");
        if (!card.has("ref")) {
            if (row.has("ref")) card.removeAll();
            return;
        }
        for (var key : List.of("status", "domain", "investigationStatus", "triggerKind")) text(card, row, key, CODE);
        for (var key : List.of("asOf", "startedAt", "recoveredAt", "eventAt")) text(card, row, key, TIME);
        if (positive(row.path("generation"))) card.set("generation", row.get("generation"));
        for (var key : List.of("probeVersion", "bindingVersion", "triggerVersion")) {
            if (row.path(key).isIntegralNumber()) card.set(key, row.get(key));
        }
        var repairs = row.path("repairAttempts");
        if (repairs.isIntegralNumber()) card.set("repairAttempts", repairs);
        if (repairs.isArray() && !row.hasNonNull("nextRef")) card.put("repairAttempts", repairs.size());
    }

    private static void block(ObjectNode card, JsonNode row, String baseId, String connectorId, boolean allowExternal) {
        String ref = row.path("blockRef").asText("");
        if (connectorId != null || row.has("connectorId") || ref.startsWith("external:")
                || "external".equals(row.path("source").textValue())) {
            if (allowExternal && baseId == null && !row.hasNonNull("baseId")) external(card, row, ref, connectorId);
            if (!card.has("blockRef") && "HIT".equals(card.path("status").textValue())) card.removeAll();
            return;
        }
        text(card, row, "blockRef", "[a-z][a-z0-9_-]{0,31}:[a-zA-Z0-9._~:=-]{1,990}");
        if (!card.has("blockRef")) return;
        if (row.path("revision").isIntegralNumber()) card.set("revision", row.get("revision"));
        else text(card, row, "revision", ID);
        if (baseId != null && baseId.matches(ID)) card.put("baseId", baseId);
        else text(card, row, "baseId", ID);
    }

    private static void external(ObjectNode card, JsonNode row, String ref, String connectorId) {
        // A requested selection constrains the returned one; it never supplies missing provenance.
        String selection = row.path("connectorId").textValue();
        if (!ref.matches(EXTERNAL_REF) || selection == null || !selection.matches(SELECTION)
                || connectorId != null && !connectorId.equals(selection)
                || row.has("source") && !"external".equals(row.get("source").textValue())
                || row.has("status") && !"HIT".equals(row.get("status").textValue())
                || "UNAVAILABLE".equals(row.path("coverage").textValue())
                || !row.path("complete").isBoolean()) return;
        var revision = row.path("revision");
        if (!(revision.isTextual() && revision.textValue().matches(ID)
                || revision.isIntegralNumber() && revision.canConvertToLong() && revision.longValue() > 0)) return;
        card.put("blockRef", ref);
        card.put("connectorId", selection);
        card.set("revision", revision);
        card.set("complete", row.get("complete"));
    }

    private static void text(ObjectNode target, JsonNode source, String key, String pattern) {
        var value = source.path(key);
        if (value.isTextual() && value.asText().matches(pattern)) target.put(key, value.asText());
    }
}
