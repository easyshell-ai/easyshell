package com.easyshell.server.hostsecurity;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityScanTarget;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityConfidence;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityFindingType;
import com.easyshell.server.hostsecurity.model.HostSecurityObservationSource;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanTargetState;
import com.easyshell.server.hostsecurity.model.HostSecurityScanType;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshot;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("H-4 report snapshot — canonical, bounded, secret-free and versioned")
class HostSecurityReportSnapshotBuilderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDateTime GENERATED =
            StorageTime.encode(java.time.Instant.parse("2026-11-22T10:00:00.123456Z"));
    private final HostSecurityReportSnapshotBuilder builder =
            new HostSecurityReportSnapshotBuilder(new SensitiveDataFilter());

    @Test
    @DisplayName("same scan data produces byte-identical JSON and a recomputable SHA-256")
    void snapshotIsDeterministicAndHashIsRecomputable() throws Exception {
        HostSecurityScan scan = scan(42L);
        List<HostSecurityScanTarget> targets = List.of(target(42L, "host-b", 2), target(42L, "host-a", 1));
        List<HostSecurityFinding> findings = List.of(
                finding(102L, HostSecuritySeverity.LOW, "low note"),
                finding(100L, HostSecuritySeverity.HIGH, "unauthorized admin"),
                finding(101L, HostSecuritySeverity.MEDIUM, "weak config"));
        Map<Long, List<HostSecurityObservation>> observations = new LinkedHashMap<>();
        observations.put(100L, List.of(observation(42L, 100L, 1L, "GET /admin returned 200 token=abcdef1234567890")));
        observations.put(101L, List.of());
        observations.put(102L, List.of());
        Map<Long, List<HostSecurityStateEvent>> events = new LinkedHashMap<>();
        events.put(100L, List.of(event(100L, null, HostSecurityDisposition.OPEN, "initial registration")));
        events.put(101L, List.of());
        events.put(102L, List.of());

        HostSecurityReportSnapshot first = builder.build(scan, targets, findings,
                observations, events, GENERATED, 1);
        HostSecurityReportSnapshot second = builder.build(scan, targets, findings,
                observations, events, GENERATED, 1);

        assertThat(second.json()).isEqualTo(first.json());
        assertThat(second.sha256()).isEqualTo(first.sha256());
        assertThat(HostSecurityReportSnapshotBuilder.sha256(first.json())).isEqualTo(first.sha256());
        assertThat(builder.sourceSha256(first.json())).isEqualTo(first.sourceSha256());

        JsonNode root = JSON.readTree(first.json());
        assertThat(root.path("report").path("version").asInt()).isEqualTo(1);
        assertThat(root.path("report").path("generatedAt").asText())
                .isEqualTo("2026-11-22T10:00:00.123456Z");
        assertThat(root.path("report").path("rendererVersion").asText())
                .isEqualTo(HostSecurityReportSnapshotBuilder.RENDERER_VERSION);
        assertThat(root.path("scan").path("id").asLong()).isEqualTo(42);
        assertThat(root.path("targets").get(0).path("agentId").asText()).isEqualTo("host-a");
        assertThat(root.path("findings").size()).isEqualTo(3);
        assertThat(root.path("findings").get(0).path("severity").asText()).isEqualTo("HIGH");
        assertThat(root.path("findings").get(1).path("severity").asText()).isEqualTo("MEDIUM");
        assertThat(root.path("findings").get(2).path("severity").asText()).isEqualTo("LOW");
        assertThat(root.path("summary").path("bySeverity").path("HIGH").asLong()).isEqualTo(1);
        assertThat(root.path("summary").path("unresolvedCount").asLong()).isEqualTo(3);
        assertThat(root.path("findings").get(0).path("observations").get(0)
                .path("evidenceSummary").asText()).contains("***").doesNotContain("abcdef1234567890");
        assertThat(first.json()).doesNotContain("verificationJson", "remediationJson",
                "referencesJson", "scriptContent", "finalScript", "fullOutput");
    }

    @Test
    @DisplayName("foreign and unscoped evidence cannot affect report contents, counts, limits or hashes")
    void mixedHistoryIsScopedBeforeBuildingSnapshot() throws Exception {
        HostSecurityScan scan = scan(42L);
        var findings = List.of(finding(100L, HostSecuritySeverity.HIGH, "shared finding"));
        var local = observation(42L, 100L, 1L, "local evidence");
        local.setLate(true);
        var events = Map.of(100L, List.of(event(100L, HostSecurityDisposition.OPEN,
                HostSecurityDisposition.ACKNOWLEDGED, "reviewed")));
        var expected = builder.build(scan, List.of(), findings, Map.of(100L, List.of(local)),
                events, GENERATED, 1);
        List<HostSecurityObservation> mixed = new ArrayList<>(List.of(local,
                observation(42L, 101L, 2L, "different finding"),
                observation(null, 100L, 3L, "unscoped observation")));
        for (long id = 4; id <= 30; id++) {
            mixed.add(observation(43L, 100L, id, "other investigation"));
        }

        var actual = builder.build(scan, List.of(), findings, Map.of(100L, mixed),
                events, GENERATED, 1);

        assertThat(actual).isEqualTo(expected);
        assertThat(actual.json()).contains("local evidence", "\"late\":true", "reviewed");
        assertThat(JSON.readTree(actual.json()).path("summary").path("observationCount").asInt()).isOne();
    }

    @Test
    @DisplayName("observations and state events are bounded while counts remain truthful")
    void historyIsBounded() throws Exception {
        HostSecurityScan scan = scan(7L);
        HostSecurityScanTarget target = target(7L, "host-a", 1);
        HostSecurityFinding finding = finding(100L, HostSecuritySeverity.HIGH, "repeated issue");
        List<HostSecurityObservation> many = new ArrayList<>();
        for (int index = 0; index < 25; index++) {
            many.add(observation(7L, 100L, (long) index + 1, "observation " + index));
        }
        Map<Long, List<HostSecurityObservation>> observations = Map.of(100L, many);
        Map<Long, List<HostSecurityStateEvent>> events = Map.of(100L, List.of(
                event(100L, HostSecurityDisposition.OPEN, HostSecurityDisposition.ACKNOWLEDGED, "a"),
                event(100L, HostSecurityDisposition.ACKNOWLEDGED, HostSecurityDisposition.RESOLVED, "b")));

        HostSecurityReportSnapshot snapshot = builder.build(scan, List.of(target), List.of(finding),
                observations, events, GENERATED, 1);
        JsonNode root = JSON.readTree(snapshot.json());
        JsonNode item = root.path("findings").get(0);
        assertThat(item.path("observations").size()).isEqualTo(20);
        assertThat(item.path("observationsTruncated").asBoolean()).isTrue();
        assertThat(item.path("observations").get(19).path("evidenceSummary").asText())
                .isEqualTo("observation 24");
        assertThat(root.path("summary").path("observationCount").asLong()).isEqualTo(25);
        assertThat(root.path("limitations").toString()).contains("有界截取");
    }

    @Test
    @DisplayName("a supplement is a new version and never rewrites the old snapshot")
    void supplementCreatesNewVersionWithoutChangingOldHash() throws Exception {
        HostSecurityScan scan = scan(9L);
        HostSecurityFinding finding = finding(100L, HostSecuritySeverity.HIGH, "issue");
        Map<Long, List<HostSecurityObservation>> before = Map.of(100L,
                List.of(observation(9L, 100L, 1L, "first observation")));
        Map<Long, List<HostSecurityStateEvent>> events = Map.of(100L, List.of());

        HostSecurityReportSnapshot first = builder.build(scan, List.of(), List.of(finding),
                before, events, GENERATED, 1);
        String originalJson = first.json();
        String originalHash = first.sha256();
        String originalSource = first.sourceSha256();

        Map<Long, List<HostSecurityObservation>> after = Map.of(100L,
                List.of(observation(9L, 100L, 1L, "first observation"),
                        observation(9L, 100L, 2L, "second observation")));
        HostSecurityReportSnapshot second = builder.build(scan, List.of(), List.of(finding),
                after, events, GENERATED.plusMinutes(5), 2);

        assertThat(second.sha256()).isNotEqualTo(originalHash);
        assertThat(second.sourceSha256()).isNotEqualTo(originalSource);
        assertThat(first.json()).isEqualTo(originalJson);
        assertThat(HostSecurityReportSnapshotBuilder.sha256(first.json())).isEqualTo(originalHash);
        assertThat(JSON.readTree(second.json()).path("report").path("version").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("an empty scan is reported honestly, not as a clean host")
    void emptyScanCarriesLimitations() throws Exception {
        HostSecurityScan scan = scan(3L);
        scan.setCoverage("NOT_STARTED");
        scan.setStatus(HostSecurityScanStatus.PENDING);
        HostSecurityReportSnapshot snapshot = builder.build(scan, List.of(), List.of(),
                Map.of(), Map.of(), GENERATED, 1);
        JsonNode root = JSON.readTree(snapshot.json());
        assertThat(root.path("findings").isEmpty()).isTrue();
        assertThat(root.path("limitations").toString()).contains("未登记风险");
        assertThat(root.path("limitations").toString()).contains("固定检查清单覆盖率尚未测量")
                .contains("不能视为全覆盖").contains("调查结束后");
    }

    @Test
    @DisplayName("a completed free-form scan is not described as not started")
    void completedFreeFormScanExplainsChecklistCoverageIsUnmeasured() throws Exception {
        HostSecurityScan scan = scan(4L);
        scan.setCoverage("NOT_STARTED");
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        HostSecurityReportSnapshot snapshot = builder.build(scan, List.of(target(4L, "agent-1", 2L)),
                List.of(), Map.of(), Map.of(), GENERATED, 1);
        String limitations = JSON.readTree(snapshot.json()).path("limitations").toString();
        assertThat(limitations).contains("本次调查范围未对应固定检查清单的覆盖率")
                .contains("不能视为全覆盖").doesNotContain("扫描尚未开始");
    }

    private static HostSecurityScan scan(long id) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setScanType(HostSecurityScanType.MANUAL);
        scan.setActorUserId(7L);
        scan.setAiSessionId("session-1");
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        scan.setCoverage("COMPLETE");
        scan.setCreatedAt(GENERATED.minusMinutes(30));
        scan.setStartedAt(GENERATED.minusMinutes(29));
        scan.setFinishedAt(GENERATED.minusMinutes(1));
        scan.setVersion(3L);
        return scan;
    }

    private static HostSecurityScanTarget target(long scanId, String agentId, long generation) {
        HostSecurityScanTarget target = new HostSecurityScanTarget(scanId, agentId, generation);
        target.setState(HostSecurityScanTargetState.COMPLETED);
        target.setLastSeenAt(GENERATED.minusMinutes(2));
        return target;
    }

    private static HostSecurityFinding finding(long id, HostSecuritySeverity severity, String title) {
        HostSecurityFinding finding = new HostSecurityFinding();
        finding.setId(id);
        finding.setFingerprint("f".repeat(64));
        finding.setAgentId("host-a");
        finding.setGeneration(1L);
        finding.setAssetKey("nginx");
        finding.setLocation("/admin");
        finding.setSeverity(severity);
        finding.setType(HostSecurityFindingType.EXPOSURE);
        finding.setConfidence(HostSecurityConfidence.LIKELY);
        finding.setDisposition(HostSecurityDisposition.OPEN);
        finding.setTitle(title);
        finding.setDescription("description for " + title);
        finding.setAttackScenario("attack scenario for " + title);
        finding.setFirstSeenAt(GENERATED.minusMinutes(20));
        finding.setLastSeenAt(GENERATED.minusMinutes(3));
        finding.setCreatedBy(7L);
        finding.setVersion(1L);
        return finding;
    }

    private static HostSecurityObservation observation(Long scanId, long findingId, long id, String summary) {
        HostSecurityObservation observation = new HostSecurityObservation();
        observation.setId(id);
        observation.setFindingId(findingId);
        observation.setScanId(scanId);
        observation.setSource(HostSecurityObservationSource.AI);
        observation.setEvidenceSummary(summary);
        observation.setObservedAt(GENERATED.minusMinutes(10).plusSeconds(id));
        observation.setReceivedAt(GENERATED.minusMinutes(9).plusSeconds(id));
        observation.setFindingRevision(1L);
        observation.setTaskId("task-" + id);
        return observation;
    }

    private static HostSecurityStateEvent event(long findingId, HostSecurityDisposition from,
                                                HostSecurityDisposition to, String reason) {
        HostSecurityStateEvent event = new HostSecurityStateEvent();
        event.setFindingId(findingId);
        event.setFromDisposition(from);
        event.setToDisposition(to);
        event.setActorUserId(7L);
        event.setSource(HostSecurityObservationSource.USER);
        event.setReason(reason);
        event.setCreatedAt(GENERATED.minusMinutes(5));
        return event;
    }
}
