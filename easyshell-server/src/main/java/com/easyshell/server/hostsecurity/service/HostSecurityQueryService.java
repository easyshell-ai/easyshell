package com.easyshell.server.hostsecurity.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityDisposition;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.HostSecuritySeverity;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingSummaryVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityObservationVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityOverviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanSummaryVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanTargetVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityStateEventVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Read projections for the security dashboard; every active Lite account sees the same data. */
@Service
public class HostSecurityQueryService {
    private static final int MAX_PAGE_SIZE = 200;

    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostSecurityFindingRepository findings;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final ObjectMapper json;

    public HostSecurityQueryService(HostSecurityScanRepository scans,
                                    HostSecurityScanTargetRepository targets,
                                    HostSecurityFindingRepository findings,
                                    HostSecurityObservationRepository observations,
                                    HostSecurityStateEventRepository stateEvents,
                                    ObjectMapper json) {
        this.scans = scans;
        this.targets = targets;
        this.findings = findings;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.json = json;
    }

    public HostSecurityScanVO scanDetail(HostSecurityScan scan) {
        List<HostSecurityScanTargetVO> targetViews = targets.findByScanId(scan.getId()).stream()
                .map(HostSecurityScanTargetVO::from).toList();
        return HostSecurityScanVO.builder()
                .id(scan.getId())
                .scanType(scan.getScanType())
                .actorUserId(scan.getActorUserId())
                .aiSessionId(scan.getAiSessionId())
                .status(scan.getStatus())
                .coverage(scan.getCoverage())
                .requestSnapshot(HostSecurityJson.readTree(json, scan.getRequestSnapshotJson()))
                .definitionSnapshot(HostSecurityJson.readTree(json, scan.getDefinitionSnapshotJson()))
                .targets(targetViews)
                .findingCount(observations.countDistinctFindingIdsByScanId(scan.getId()))
                .observationCount(observations.countByScanId(scan.getId()))
                .scheduledTaskId(scan.getScheduledTaskId())
                .occurrenceId(scan.getOccurrenceId())
                .reportState(scan.getReportState())
                .notificationState(scan.getNotificationState())
                .createdAt(scan.getCreatedAt())
                .startedAt(scan.getStartedAt())
                .finishedAt(scan.getFinishedAt())
                .version(scan.getVersion())
                .build();
    }

    public HostSecurityScanPageVO scans(String status, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        HostSecurityScanStatus statusFilter = parseScanStatus(status);
        PageRequest request = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id")));
        Page<HostSecurityScan> result = scans.search(statusFilter, request);
        List<Long> scanIds = result.getContent().stream().map(HostSecurityScan::getId).toList();
        Map<Long, Long> targetCounts = scanIds.isEmpty()
                ? Map.of() : counts(targets.countByScanIdIn(scanIds));
        Map<Long, Long> findingCounts = scanIds.isEmpty()
                ? Map.of() : counts(observations.countDistinctFindingIdsByScanIds(scanIds));
        List<HostSecurityScanSummaryVO> items = result.getContent().stream()
                .map(scan -> new HostSecurityScanSummaryVO(
                        scan.getId(), scan.getScanType(), scan.getActorUserId(), scan.getStatus(),
                        scan.getCoverage(), scan.getCreatedAt(), scan.getStartedAt(), scan.getFinishedAt(),
                        targetCounts.getOrDefault(scan.getId(), 0L),
                        findingCounts.getOrDefault(scan.getId(), 0L)))
                .toList();
        return new HostSecurityScanPageVO(items, result.getNumber(), result.getSize(),
                result.getTotalElements(), result.getTotalPages());
    }

    public HostSecurityFindingPageVO findings(String severity, String status, String host,
                                              String keyword, Long scanId, int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        HostSecuritySeverity severityFilter = parseSeverity(severity);
        HostSecurityDisposition dispositionFilter = parseDisposition(status);
        String hostFilter = blankToNull(host);
        String keywordFilter = blankToNull(keyword);
        if (keywordFilter != null) keywordFilter = "%" + keywordFilter.toLowerCase(Locale.ROOT) + "%";
        PageRequest request = PageRequest.of(safePage, safeSize,
                Sort.by(Sort.Direction.DESC, "lastSeenAt").and(Sort.by(Sort.Direction.DESC, "id")));
        Page<HostSecurityFinding> result = findings.search(severityFilter, dispositionFilter,
                hostFilter, scanId, keywordFilter, request);
        return new HostSecurityFindingPageVO(result.getContent().stream()
                .map(HostSecurityFindingSummaryVO::from).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }

    public HostSecurityFindingDetailVO findingDetail(HostSecurityFinding finding) {
        return HostSecurityFindingDetailVO.builder()
                .id(finding.getId())
                .fingerprint(finding.getFingerprint())
                .agentId(finding.getAgentId())
                .generation(finding.getGeneration())
                .assetKey(finding.getAssetKey())
                .location(finding.getLocation())
                .severity(finding.getSeverity())
                .type(finding.getType())
                .confidence(finding.getConfidence())
                .disposition(finding.getDisposition())
                .title(finding.getTitle())
                .description(finding.getDescription())
                .attackScenario(finding.getAttackScenario())
                .verification(HostSecurityJson.readTree(json, finding.getVerificationJson()))
                .remediation(HostSecurityJson.readTree(json, finding.getRemediationJson()))
                .references(HostSecurityJson.readTree(json, finding.getReferencesJson()))
                .firstSeenAt(finding.getFirstSeenAt())
                .lastSeenAt(finding.getLastSeenAt())
                .resolvedAt(finding.getResolvedAt())
                .acceptedUntil(finding.getAcceptedUntil())
                .createdBy(finding.getCreatedBy())
                .createdAt(finding.getCreatedAt())
                .updatedAt(finding.getUpdatedAt())
                .version(finding.getVersion())
                .observations(observations.findByFindingIdOrderByReceivedAtDescIdDesc(finding.getId())
                        .stream().map(HostSecurityObservationVO::from).toList())
                .stateEvents(stateEvents.findByFindingIdOrderByCreatedAtAscIdAsc(finding.getId())
                        .stream().map(HostSecurityStateEventVO::from).toList())
                .build();
    }

    public HostSecurityOverviewVO overview() {
        Map<String, Long> bySeverity = new LinkedHashMap<>();
        for (HostSecuritySeverity severity : HostSecuritySeverity.values()) bySeverity.put(severity.name(), 0L);
        for (Object[] row : findings.countGroupedBySeverity()) {
            bySeverity.put(((HostSecuritySeverity) row[0]).name(), ((Number) row[1]).longValue());
        }
        Map<String, Long> byDisposition = new LinkedHashMap<>();
        for (HostSecurityDisposition disposition : HostSecurityDisposition.values()) {
            byDisposition.put(disposition.name(), 0L);
        }
        long unresolved = 0;
        for (Object[] row : findings.countGroupedByDisposition()) {
            HostSecurityDisposition disposition = (HostSecurityDisposition) row[0];
            long count = ((Number) row[1]).longValue();
            byDisposition.put(disposition.name(), count);
            if (disposition.unresolved()) unresolved += count;
        }
        long activeScans = scans.countByStatusIn(List.of(HostSecurityScanStatus.PENDING,
                HostSecurityScanStatus.RUNNING, HostSecurityScanStatus.WAITING));
        return new HostSecurityOverviewVO(findings.count(), unresolved, activeScans, bySeverity, byDisposition);
    }

    private static HostSecurityScanStatus parseScanStatus(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecurityScanStatus.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported status filter");
        }
    }

    private static Map<Long, Long> counts(List<Object[]> rows) {
        Map<Long, Long> counts = new LinkedHashMap<>();
        if (rows == null) return counts;
        for (Object[] row : rows) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) continue;
            counts.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        return counts;
    }

    private static HostSecuritySeverity parseSeverity(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecuritySeverity.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported severity filter");
        }
    }

    private static HostSecurityDisposition parseDisposition(String value) {
        String normalized = blankToNull(value);
        if (normalized == null) return null;
        try {
            return HostSecurityDisposition.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Unsupported status filter");
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
