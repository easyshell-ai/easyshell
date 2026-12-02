package com.easyshell.server.hostsecurity.report;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityObservation;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.entity.HostSecurityStateEvent;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Transactional half of report generation. It locks the scan row, freezes a new snapshot and
 * allocates at most one report version per content state. Rendering happens outside this
 * transaction so a slow PDF never holds a database connection or blocks finding updates.
 */
@Service
public class HostSecurityReportTransactionService {
    private final HostSecurityScanRepository scans;
    private final HostSecurityScanTargetRepository targets;
    private final HostSecurityFindingRepository findings;
    private final HostSecurityObservationRepository observations;
    private final HostSecurityStateEventRepository stateEvents;
    private final HostSecurityReportRepository reports;
    private final HostSecurityReportSnapshotBuilder snapshots;

    public HostSecurityReportTransactionService(HostSecurityScanRepository scans,
                                                HostSecurityScanTargetRepository targets,
                                                HostSecurityFindingRepository findings,
                                                HostSecurityObservationRepository observations,
                                                HostSecurityStateEventRepository stateEvents,
                                                HostSecurityReportRepository reports,
                                                HostSecurityReportSnapshotBuilder snapshots) {
        this.scans = scans;
        this.targets = targets;
        this.findings = findings;
        this.observations = observations;
        this.stateEvents = stateEvents;
        this.reports = reports;
        this.snapshots = snapshots;
    }

    /**
     * Returns the report for the scan's current snapshot content. A changed observation or
     * disposition creates version N+1; an unchanged state reuses the existing row (double
     * click/concurrent POST). A FAILED row is returned for an in-place render retry.
     */
    @Transactional
    public HostSecurityReport prepare(Long scanId, Long actorUserId) {
        return prepare(scanId, actorUserId, false);
    }

    @Transactional
    public HostSecurityReport prepare(Long scanId, Long actorUserId, boolean supplement) {
        if (scanId == null || scanId <= 0) throw new BusinessException(404, "SCAN_NOT_FOUND");
        if (actorUserId == null || actorUserId <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
        HostSecurityScan scan = scans.lockById(scanId)
                .orElseThrow(() -> new BusinessException(404, "SCAN_NOT_FOUND"));

        var targetList = targets.findByScanId(scanId);
        List<Long> findingIds = observations.findFindingIdsByScanId(scanId);
        if (scan.getStatus() == com.easyshell.server.hostsecurity.model.HostSecurityScanStatus.PENDING
                && scan.getStartedAt() == null
                && (scan.getAiRunId() == null || scan.getAiRunId().isBlank())
                && findingIds.isEmpty()) {
            throw new BusinessException(409, "SCAN_NOT_STARTED: 调查尚未启动，暂无可生成结论报告的调查材料");
        }
        // A PDF is a conclusion artifact: only a terminal investigation may produce one.
        // In-progress UI snapshots are not reports and must not be downloadable as final.
        if (scan.getStatus() == null || !scan.getStatus().terminal()) {
            throw new BusinessException(409, "SCAN_NOT_TERMINAL: 调查尚未结束，结束调查后才能生成正式报告");
        }
        List<HostSecurityFinding> findingList = findingIds.isEmpty()
                ? List.of() : findings.findAllById(findingIds);
        Map<Long, List<HostSecurityObservation>> observationMap = new LinkedHashMap<>();
        Map<Long, List<HostSecurityStateEvent>> eventMap = new LinkedHashMap<>();
        for (Long findingId : findingIds) {
            observationMap.put(findingId,
                    observations.findByFindingIdOrderByReceivedAtDescIdDesc(findingId));
            eventMap.put(findingId,
                    stateEvents.findByFindingIdOrderByCreatedAtAscIdAsc(findingId));
        }

        LocalDateTime generatedAt = LocalDateTime.now();
        HostSecurityReportSnapshot preview = snapshots.build(scan, targetList, findingList,
                observationMap, eventMap, generatedAt, 1);
        Optional<HostSecurityReport> latest = reports.findFirstByScanIdOrderByReportVersionDesc(scanId);
        if (latest.isPresent()) {
            HostSecurityReport existing = latest.get();
            String existingSource = snapshots.sourceSha256(existing.getSnapshotJson());
            if (!supplement && Objects.equals(existingSource, preview.sourceSha256())) {
                return existing;
            }
            int nextVersion = existing.getReportVersion() + 1;
            HostSecurityReportSnapshot next = snapshots.build(scan, targetList, findingList,
                    observationMap, eventMap, generatedAt, nextVersion);
            return insert(scan, next, nextVersion);
        }
        return insert(scan, preview, 1);
    }

    @Transactional
    public boolean claimRender(Long reportId) {
        if (reportId == null || reportId <= 0) return false;
        return reports.claimRender(reportId, HostSecurityReportStatus.RENDERING,
                List.of(HostSecurityReportStatus.PENDING, HostSecurityReportStatus.FAILED)) == 1;
    }

    @Transactional
    public void markReady(Long reportId, HostSecurityReportStorage.Stored stored,
                          LocalDateTime generatedAt) {
        HostSecurityReport report = reports.findById(reportId)
                .orElseThrow(() -> new BusinessException(404, "REPORT_NOT_FOUND"));
        report.setStatus(HostSecurityReportStatus.READY);
        report.setFileKey(stored.fileKey());
        report.setPdfSha256(stored.sha256());
        report.setMime("application/pdf");
        report.setSizeBytes(stored.sizeBytes());
        report.setGeneratedAt(generatedAt);
        report.setLastError(null);
        reports.saveAndFlush(report);
        scans.updateReportState(report.getScanId(), "READY");
    }

    @Transactional
    public void markFailed(Long reportId, String error) {
        HostSecurityReport report = reports.findById(reportId).orElse(null);
        if (report == null) return;
        report.setStatus(HostSecurityReportStatus.FAILED);
        report.setFileKey(null);
        report.setPdfSha256(null);
        report.setSizeBytes(null);
        report.setGeneratedAt(null);
        report.setLastError(bounded(error, 500));
        reports.saveAndFlush(report);
        scans.updateReportState(report.getScanId(), "FAILED");
    }

    @Transactional
    public void markUnknown(Long reportId, String error) {
        HostSecurityReport report = reports.findById(reportId).orElse(null);
        if (report == null) return;
        report.setStatus(HostSecurityReportStatus.UNKNOWN);
        report.setLastError(bounded(error, 500));
        reports.saveAndFlush(report);
        scans.updateReportState(report.getScanId(), "UNKNOWN");
    }

    public Optional<HostSecurityReport> latest(Long scanId) {
        return reports.findFirstByScanIdOrderByReportVersionDesc(scanId);
    }

    private HostSecurityReport insert(HostSecurityScan scan, HostSecurityReportSnapshot snapshot,
                                      int version) {
        HostSecurityReport report = new HostSecurityReport();
        report.setScanId(scan.getId());
        report.setReportVersion(version);
        report.setSnapshotJson(snapshot.json());
        report.setSnapshotSha256(snapshot.sha256());
        report.setRendererVersion(HostSecurityReportSnapshotBuilder.RENDERER_VERSION);
        report.setStatus(HostSecurityReportStatus.PENDING);
        report.setMime("application/pdf");
        reports.saveAndFlush(report);
        scans.updateReportState(scan.getId(), "PENDING");
        return report;
    }

    private static String bounded(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
