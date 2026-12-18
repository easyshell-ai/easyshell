package com.easyshell.server.hostsecurity.report;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Builds the deterministic, bounded report snapshot. Only the fields needed by the report are
 * copied: no full task output, no scripts, no credentials. Every text value is passed through
 * the existing {@link SensitiveDataFilter}, and array ordering is fixed so the stored SHA-256
 * can be recomputed byte-for-byte from the persisted JSON.
 */
@Component
public class HostSecurityReportSnapshotBuilder {
    /** Renderer identity is stored even if rendering later fails; retry never changes it. */
    public static final String RENDERER_VERSION = "h4-pdfbox-2.0.37-2";
    public static final int SCHEMA_VERSION = 1;

    static final int MAX_SNAPSHOT_BYTES = 8 * 1024 * 1024;
    static final int MAX_FINDINGS = 500;
    static final int MAX_OBSERVATIONS_PER_FINDING = 20;
    static final int MAX_STATE_EVENTS_PER_FINDING = 50;
    static final int MAX_TITLE = 255;
    static final int MAX_DESCRIPTION = 4000;
    static final int MAX_EVIDENCE = 1000;
    static final int MAX_REASON = 500;
    static final int MAX_REFERENCE = 500;

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SensitiveDataFilter sensitive;

    public HostSecurityReportSnapshotBuilder(SensitiveDataFilter sensitive) {
        this.sensitive = sensitive;
    }

    public HostSecurityReportSnapshot build(HostSecurityScan scan,
                                            List<HostSecurityScanTarget> targets,
                                            List<HostSecurityFinding> findings,
                                            Map<Long, List<HostSecurityObservation>> observations,
                                            Map<Long, List<HostSecurityStateEvent>> stateEvents,
                                            LocalDateTime generatedAt,
                                            int reportVersion) {
        if (scan == null || scan.getId() == null) throw new BusinessException(400, "SCAN_REQUIRED");
        if (reportVersion < 1) throw new IllegalArgumentException("reportVersion must be positive");
        List<HostSecurityScanTarget> safeTargets = targets == null ? List.of() : targets;
        List<HostSecurityFinding> safeFindings = findings == null ? List.of() : findings;
        // Scope before counting, truncating or hashing, even if a caller supplied mixed history.
        Map<Long, List<HostSecurityObservation>> safeObservations = new HashMap<>();
        if (observations != null) {
            for (HostSecurityFinding finding : safeFindings) {
                Long id = finding.getId();
                safeObservations.put(id, observations.getOrDefault(id, List.of()).stream()
                        .filter(o -> scan.getId().equals(o.getScanId()) && id.equals(o.getFindingId()))
                        .toList());
            }
        }
        Map<Long, List<HostSecurityStateEvent>> safeEvents = stateEvents == null ? Map.of() : stateEvents;

        ObjectNode source = NODES.objectNode();
        source.put("schemaVersion", SCHEMA_VERSION);
        source.set("scan", scanNode(scan));
        source.set("summary", summaryNode(safeTargets, safeFindings, safeObservations));
        source.set("targets", targetsNode(scan, safeTargets));
        source.set("findings", findingsNode(safeFindings, safeObservations, safeEvents));
        source.set("limitations", limitationsNode(scan, safeFindings, safeObservations, safeEvents));

        String sourceJson = write(source);
        String sourceSha256 = sha256(sourceJson);

        ObjectNode report = NODES.objectNode();
        report.put("version", reportVersion);
        report.put("generatedAt", timestamp(generatedAt));
        report.put("rendererVersion", RENDERER_VERSION);
        report.put("sourceSha256", sourceSha256);

        ObjectNode root = NODES.objectNode();
        root.put("schemaVersion", SCHEMA_VERSION);
        root.set("report", report);
        source.fields().forEachRemaining(field -> {
            if (!"schemaVersion".equals(field.getKey())) root.set(field.getKey(), field.getValue());
        });
        String json = write(root);
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
            throw new BusinessException(413, "REPORT_SNAPSHOT_TOO_LARGE");
        }
        return new HostSecurityReportSnapshot(json, sha256(json), sourceSha256);
    }

    /** Recomputes the content identity from a persisted snapshot; report metadata is excluded. */
    public String sourceSha256(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) return null;
        try {
            JsonNode parsed = JSON.readTree(snapshotJson);
            if (!parsed.isObject()) return null;
            ObjectNode copy = ((ObjectNode) parsed).deepCopy();
            copy.remove("report");
            return sha256(write(copy));
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 unavailable", failure);
        }
    }

    private ObjectNode scanNode(HostSecurityScan scan) {
        ObjectNode node = NODES.objectNode();
        node.put("id", scan.getId());
        node.put("type", name(scan.getScanType()));
        node.put("status", name(scan.getStatus()));
        node.put("coverage", scan.getCoverage() == null ? "NOT_STARTED" : scan.getCoverage());
        if (scan.getAiSummary() != null) node.put("aiSummary", text(scan.getAiSummary(), 8000));
        node.put("actorUserId", scan.getActorUserId());
        node.put("aiSessionId", scan.getAiSessionId());
        putNullable(node, "scheduledTaskId", scan.getScheduledTaskId());
        node.put("occurrenceId", scan.getOccurrenceId());
        node.put("createdAt", timestamp(scan.getCreatedAt()));
        node.put("startedAt", timestamp(scan.getStartedAt()));
        node.put("finishedAt", timestamp(scan.getFinishedAt()));
        if (scan.getStatus() != null && !scan.getStatus().terminal()) {
            node.put("stageSnapshot", true);
        }
        JsonNode reqNode = parse(scan.getRequestSnapshotJson());
        if (reqNode != null && reqNode.isObject()) {
            String objective = text(reqNode.path("objective").asText(null), MAX_DESCRIPTION);
            String scope = text(reqNode.path("scope").asText(null), MAX_DESCRIPTION);
            if (objective != null) node.put("objective", objective);
            if (scope != null) node.put("scope", scope);
        }
        return node;
    }

    private ObjectNode summaryNode(List<HostSecurityScanTarget> targets,
                                   List<HostSecurityFinding> findings,
                                   Map<Long, List<HostSecurityObservation>> observations) {
        ObjectNode node = NODES.objectNode();
        node.put("targetCount", targets.size());
        node.put("findingCount", findings.size());
        long observationCount = findings.stream()
                .mapToLong(finding -> observations.getOrDefault(finding.getId(), List.of()).size())
                .sum();
        node.put("observationCount", observationCount);
        node.put("findingsTruncated", findings.size() > MAX_FINDINGS);

        ObjectNode bySeverity = NODES.objectNode();
        for (HostSecuritySeverity severity : HostSecuritySeverity.values()) {
            bySeverity.put(severity.name(), findings.stream()
                    .filter(finding -> finding.getSeverity() == severity).count());
        }
        node.set("bySeverity", bySeverity);

        ObjectNode byDisposition = NODES.objectNode();
        for (HostSecurityDisposition disposition : HostSecurityDisposition.values()) {
            byDisposition.put(disposition.name(), findings.stream()
                    .filter(finding -> finding.getDisposition() == disposition).count());
        }
        node.set("byDisposition", byDisposition);
        node.put("unresolvedCount", findings.stream()
                .filter(finding -> finding.getDisposition() != null
                        && finding.getDisposition().unresolved()).count());
        return node;
    }

    private ArrayNode targetsNode(HostSecurityScan scan, List<HostSecurityScanTarget> targets) {
        Map<String, JsonNode> definitionTargets = new java.util.LinkedHashMap<>();
        JsonNode defNode = parse(scan.getDefinitionSnapshotJson());
        if (defNode != null && defNode.path("targets").isArray()) {
            for (JsonNode item : defNode.path("targets")) {
                String aid = item.path("agentId").asText(null);
                if (aid != null && !aid.isBlank()) definitionTargets.put(aid, item);
            }
        }
        List<HostSecurityScanTarget> ordered = new ArrayList<>(targets);
        ordered.sort(Comparator.comparing((HostSecurityScanTarget target) -> target.getId().getAgentId())
                .thenComparingLong(target -> target.getId().getGeneration()));
        ArrayNode array = NODES.arrayNode();
        for (HostSecurityScanTarget target : ordered) {
            ObjectNode node = NODES.objectNode();
            String agentId = target.getId().getAgentId();
            node.put("agentId", agentId);
            node.put("generation", target.getId().getGeneration());
            JsonNode snap = definitionTargets.get(agentId);
            if (snap != null) {
                String hostname = text(snap.path("hostname").asText(null), 255);
                String ip = text(snap.path("ip").asText(null), 128);
                if (hostname != null) node.put("hostname", hostname);
                if (ip != null) node.put("ip", ip);
            }
            node.put("state", name(target.getState()));
            node.put("lastSeenAt", timestamp(target.getLastSeenAt()));
            array.add(node);
        }
        return array;
    }

    private ArrayNode findingsNode(List<HostSecurityFinding> findings,
                                   Map<Long, List<HostSecurityObservation>> observations,
                                   Map<Long, List<HostSecurityStateEvent>> stateEvents) {
        List<HostSecurityFinding> ordered = new ArrayList<>(findings);
        ordered.sort(Comparator.comparingInt((HostSecurityFinding finding) -> severityRank(finding.getSeverity()))
                .thenComparingLong(HostSecurityFinding::getId));
        ArrayNode array = NODES.arrayNode();
        for (HostSecurityFinding finding : ordered.stream().limit(MAX_FINDINGS).toList()) {
            List<HostSecurityObservation> allObservations = new ArrayList<>(
                    observations.getOrDefault(finding.getId(), List.of()));
            allObservations.sort(Comparator.comparing(HostSecurityObservation::getReceivedAt,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(HostSecurityObservation::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())));
            int observationStart = Math.max(0, allObservations.size() - MAX_OBSERVATIONS_PER_FINDING);
            List<HostSecurityObservation> includedObservations =
                    allObservations.subList(observationStart, allObservations.size());

            List<HostSecurityStateEvent> allEvents = new ArrayList<>(
                    stateEvents.getOrDefault(finding.getId(), List.of()));
            allEvents.sort(Comparator.comparing(HostSecurityStateEvent::getCreatedAt,
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(HostSecurityStateEvent::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())));
            int eventStart = Math.max(0, allEvents.size() - MAX_STATE_EVENTS_PER_FINDING);
            List<HostSecurityStateEvent> includedEvents = allEvents.subList(eventStart, allEvents.size());

            ObjectNode node = NODES.objectNode();
            node.put("id", finding.getId());
            node.put("fingerprint", finding.getFingerprint());
            node.put("agentId", finding.getAgentId());
            node.put("generation", finding.getGeneration());
            node.put("assetKey", finding.getAssetKey());
            node.put("location", finding.getLocation());
            node.put("severity", name(finding.getSeverity()));
            node.put("type", name(finding.getType()));
            node.put("confidence", name(finding.getConfidence()));
            node.put("disposition", name(finding.getDisposition()));
            node.put("title", text(finding.getTitle(), MAX_TITLE));
            node.put("description", text(finding.getDescription(), MAX_DESCRIPTION));
            node.put("attackScenario", text(finding.getAttackScenario(), MAX_DESCRIPTION));
            String rationale = text(finding.getSeverityRationale(), MAX_DESCRIPTION);
            if (rationale != null) {
                node.put("severityRationale", rationale);
            }
            node.put("firstSeenAt", timestamp(finding.getFirstSeenAt()));
            node.put("lastSeenAt", timestamp(finding.getLastSeenAt()));
            node.put("resolvedAt", timestamp(finding.getResolvedAt()));
            node.put("acceptedUntil", timestamp(finding.getAcceptedUntil()));
            node.put("revision", finding.getVersion());
            node.put("verificationProvided", provided(finding.getVerificationJson()));
            node.put("remediationProvided", provided(finding.getRemediationJson()));
            node.put("references", referencesNode(finding.getReferencesJson()));
            node.put("cves", cvesNode(finding.getReferencesJson()));
            node.put("observationsTruncated",
                    allObservations.size() > MAX_OBSERVATIONS_PER_FINDING);
            node.set("observations", observationsNode(includedObservations));
            node.put("stateEventsTruncated", allEvents.size() > MAX_STATE_EVENTS_PER_FINDING);
            node.set("stateEvents", stateEventsNode(includedEvents));
            array.add(node);
        }
        return array;
    }

    private ArrayNode observationsNode(List<HostSecurityObservation> observations) {
        ArrayNode array = NODES.arrayNode();
        for (HostSecurityObservation observation : observations) {
            ObjectNode node = NODES.objectNode();
            node.put("id", observation.getId());
            node.put("source", name(observation.getSource()));
            node.put("observedAt", timestamp(observation.getObservedAt()));
            node.put("receivedAt", timestamp(observation.getReceivedAt()));
            node.put("late", observation.isLate());
            putNullable(node, "resultCode", observation.getResultCode());
            node.put("findingRevision", observation.getFindingRevision());
            node.put("taskId", observation.getTaskId());
            node.put("jobId", observation.getJobId());
            node.put("evidenceSummary", text(observation.getEvidenceSummary(), MAX_EVIDENCE));
            array.add(node);
        }
        return array;
    }

    private ArrayNode stateEventsNode(List<HostSecurityStateEvent> events) {
        ArrayNode array = NODES.arrayNode();
        for (HostSecurityStateEvent event : events) {
            ObjectNode node = NODES.objectNode();
            node.put("id", event.getId());
            node.put("from", name(event.getFromDisposition()));
            node.put("to", name(event.getToDisposition()));
            node.put("actorUserId", event.getActorUserId());
            node.put("source", name(event.getSource()));
            node.put("reason", text(event.getReason(), MAX_REASON));
            node.put("createdAt", timestamp(event.getCreatedAt()));
            array.add(node);
        }
        return array;
    }

    private ArrayNode referencesNode(String referencesJson) {
        ArrayNode array = NODES.arrayNode();
        JsonNode parsed = parse(referencesJson);
        if (parsed == null || !parsed.isArray()) return array;
        for (JsonNode reference : parsed) {
            if (array.size() >= 20) break;
            if (!reference.isObject()) continue;
            ObjectNode node = NODES.objectNode();
            node.put("label", text(reference.path("label").asText(null), MAX_REFERENCE));
            node.put("url", text(reference.path("url").asText(null), MAX_REFERENCE));
            node.put("note", text(reference.path("note").asText(null), MAX_REFERENCE));
            array.add(node);
        }
        return array;
    }

    /** CVE identifiers are copied only as text; the renderer never follows external links. */
    private ArrayNode cvesNode(String referencesJson) {
        ArrayNode array = NODES.arrayNode();
        JsonNode parsed = parse(referencesJson);
        if (parsed == null || !parsed.isArray()) return array;
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        for (JsonNode reference : parsed) {
            collectCves(reference.path("label").asText(""), values);
            collectCves(reference.path("note").asText(""), values);
            collectCves(reference.path("url").asText(""), values);
        }
        values.stream().limit(20).forEach(array::add);
        return array;
    }

    private static void collectCves(String value, java.util.Set<String> target) {
        if (value == null) return;
        var matcher = java.util.regex.Pattern.compile("CVE-\\d{4}-\\d{4,}",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(value);
        while (matcher.find()) target.add(matcher.group().toUpperCase(Locale.ROOT));
    }

    private ArrayNode limitationsNode(HostSecurityScan scan,
                                      List<HostSecurityFinding> findings,
                                      Map<Long, List<HostSecurityObservation>> observations,
                                      Map<Long, List<HostSecurityStateEvent>> stateEvents) {
        ArrayNode array = NODES.arrayNode();
        HostSecurityScanStatus status = scan.getStatus();
        if (status != HostSecurityScanStatus.COMPLETED) {
            array.add("扫描状态为 " + name(status) + "，报告只覆盖实际完成的检查面。");
        }
        if (scan.getCoverage() == null || scan.getCoverage().isBlank()
                || "NOT_STARTED".equalsIgnoreCase(scan.getCoverage())) {
            if (scan.getStatus() != null && scan.getStatus().terminal()) {
                array.add("本次调查范围未对应固定检查清单的覆盖率；请结合实际范围、目标状态和证据判断，不能视为全覆盖。");
            } else {
                array.add("固定检查清单覆盖率尚未测量；调查结束后请结合实际范围和证据判断，不能视为全覆盖。");
            }
        }
        if (findings.isEmpty()) {
            array.add("本次扫描未登记风险；这不代表主机不存在风险，需结合调查范围判断。");
        }
        if (findings.stream().anyMatch(finding -> !provided(finding.getVerificationJson()))) {
            array.add("部分风险未提供自动验证，需要人工确认。");
        }
        if (findings.size() > MAX_FINDINGS
                || observations.values().stream().anyMatch(list -> list.size() > MAX_OBSERVATIONS_PER_FINDING)
                || stateEvents.values().stream().anyMatch(list -> list.size() > MAX_STATE_EVENTS_PER_FINDING)) {
            array.add("报告快照对部分历史记录做了有界截取。");
        }
        if (findings.stream().anyMatch(finding -> !provided(finding.getReferencesJson()))) {
            array.add("部分风险没有 CVE 或外部参考资料。");
        }
        return array;
    }

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    private static boolean provided(String json) {
        return json != null && !json.isBlank() && !"null".equals(json.trim());
    }

    private String text(String value, int max) {
        if (value == null) return null;
        String filtered = sensitive.filter(value);
        if (filtered == null) return null;
        String trimmed = filtered.trim();
        if (trimmed.isEmpty()) return null;
        return truncate(trimmed, max);
    }

    private static String truncate(String value, int maxCodePoints) {
        if (value.codePointCount(0, value.length()) <= maxCodePoints) return value;
        int end = value.offsetByCodePoints(0, maxCodePoints - 1);
        return value.substring(0, end) + "…";
    }

    private static String timestamp(LocalDateTime value) {
        return value == null ? null : StorageTime.iso(value.truncatedTo(ChronoUnit.MICROS));
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static int severityRank(HostSecuritySeverity severity) {
        if (severity == HostSecuritySeverity.HIGH) return 0;
        if (severity == HostSecuritySeverity.MEDIUM) return 1;
        return 2;
    }

    private static void putNullable(ObjectNode node, String field, Number value) {
        if (value == null) node.putNull(field);
        else node.put(field, value.longValue());
    }

    private static String write(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize report snapshot", failure);
        }
    }
}
