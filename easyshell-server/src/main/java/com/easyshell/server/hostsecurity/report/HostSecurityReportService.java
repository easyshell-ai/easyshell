package com.easyshell.server.hostsecurity.report;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportVO;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Report orchestration: snapshot selection, PDF rendering, immutable storage and audited
 * download. It never dispatches a Shell task, never calls a model and never touches scan
 * status; a renderer/storage failure only marks the report FAILED and can be retried in place.
 */
@Slf4j
@Service
public class HostSecurityReportService {
    private static final int MAX_ERROR = 500;
    private static final Duration RENDER_TIMEOUT = Duration.ofMinutes(15);

    private final HostSecurityReportTransactionService transactions;
    private final HostSecurityReportRepository reports;
    private final HostSecurityPdfRenderer renderer;
    private final HostSecurityReportStorage storage;
    private final AuditLogService audit;
    private final ObjectMapper json;

    public HostSecurityReportService(HostSecurityReportTransactionService transactions,
                                     HostSecurityReportRepository reports,
                                     HostSecurityPdfRenderer renderer,
                                     HostSecurityReportStorage storage,
                                     AuditLogService audit,
                                     ObjectMapper json) {
        this.transactions = transactions;
        this.reports = reports;
        this.renderer = renderer;
        this.storage = storage;
        this.audit = audit;
        this.json = json;
    }

    public HostSecurityReport generate(HostSecurityScan scan, ActiveUser actor, String clientIp) {
        return generate(scan, actor, clientIp, false);
    }

    public HostSecurityReport generate(HostSecurityScan scan, ActiveUser actor, String clientIp,
                                       boolean supplement) {
        requireActor(actor);
        if (scan == null || scan.getId() == null) throw new BusinessException(404, "SCAN_NOT_FOUND");
        HostSecurityReport report;
        try {
            report = transactions.prepare(scan.getId(), actor.id(), supplement);
        } catch (DataIntegrityViolationException race) {
            // The scan row lock is the primary guard; this fallback covers an externally
            // inserted row or an environment where the lock is advisory. Both requests must
            // still observe the one committed version.
            report = transactions.latest(scan.getId())
                    .orElseThrow(() -> new BusinessException(409, "REPORT_VERSION_CONFLICT"));
        }
        if (report.getStatus() != HostSecurityReportStatus.READY) {
            LocalDateTime cutoff = LocalDateTime.now().minus(RENDER_TIMEOUT);
            if (report.renderExpired(cutoff)) expireRender(report.getId(), cutoff);
            renderInPlace(report.getId(), actor, clientIp);
            report = reports.findById(report.getId()).orElse(report);
        }
        return report;
    }

    // Polling clients disable retry while a report is in flight. Release abandoned claims
    // in bounded batches, without restarting any rendering work on application startup.
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void recoverAbandonedRenders() {
        LocalDateTime cutoff = LocalDateTime.now().minus(RENDER_TIMEOUT);
        List<Long> expired = reports.findExpiredRenderIds(
                List.of(HostSecurityReportStatus.PENDING, HostSecurityReportStatus.RENDERING),
                cutoff, PageRequest.of(0, 25));
        for (Long id : expired) {
            try {
                expireRender(id, cutoff);
            } catch (RuntimeException failure) {
                log.warn("Cannot expire security report render report={} class={}",
                        id, failure.getClass().getSimpleName());
            }
        }
    }

    private void expireRender(Long reportId, LocalDateTime cutoff) {
        String abandonedKey = transactions.expireRender(reportId, cutoff);
        if (abandonedKey != null) storage.delete(abandonedKey);
    }

    public List<HostSecurityReportVO> list(Long scanId) {
        return reports.findByScanIdOrderByReportVersionDesc(scanId).stream()
                .map(HostSecurityReportVO::from).toList();
    }

    public HostSecurityReportDetailVO detail(HostSecurityReport report) {
        if (report == null) throw new BusinessException(404, "REPORT_NOT_FOUND");
        JsonNode snapshot;
        try {
            snapshot = json.readTree(report.getSnapshotJson());
        } catch (IOException invalid) {
            snapshot = null;
        }
        return HostSecurityReportDetailVO.from(report, snapshot);
    }

    public Download download(HostSecurityReport report, ActiveUser actor, String clientIp) {
        requireActor(actor);
        if (report == null) throw new BusinessException(404, "REPORT_NOT_FOUND");
        if (report.getStatus() != HostSecurityReportStatus.READY
                || report.getFileKey() == null || report.getPdfSha256() == null
                || report.getSizeBytes() == null || report.getSizeBytes() <= 0) {
            throw new BusinessException(409, "REPORT_NOT_READY");
        }
        byte[] pdf;
        try {
            pdf = storage.read(report.getFileKey(), report.getSizeBytes(), report.getPdfSha256());
        } catch (BusinessException missing) {
            throw missing;
        } catch (IOException failure) {
            log.warn("Security report file unavailable report={} reason={}", report.getId(),
                    failure.getClass().getSimpleName());
            throw new BusinessException(409, "REPORT_FILE_INTEGRITY_FAILED");
        }
        // Download is a high-risk evidence export: if the audit write fails, no bytes leave.
        audit.logSync(actor.id(), actor.username(), "SECURITY_REPORT_DOWNLOAD",
                "host_security_report", String.valueOf(report.getId()),
                "scan=" + report.getScanId() + ";version=" + report.getReportVersion()
                        + ";pdfSha256=" + report.getPdfSha256() + ";size=" + report.getSizeBytes(),
                clientIp, "success");
        String fileName = HostSecurityReportStorage.downloadName(
                report.getScanId(), report.getReportVersion());
        return new Download(fileName, pdf);
    }

    private void renderInPlace(Long reportId, ActiveUser actor, String clientIp) {
        HostSecurityReport report = transactions.claimRender(reportId).orElse(null);
        if (report == null) return;
        String attemptKey = report.getFileKey();
        try {
            String actualHash = HostSecurityReportSnapshotBuilder.sha256(report.getSnapshotJson());
            if (!actualHash.equalsIgnoreCase(report.getSnapshotSha256())) {
                throw new ReportRenderException("SNAPSHOT_HASH_MISMATCH: stored snapshot does not match snapshot_sha256");
            }
            byte[] pdf = renderer.render(report.getSnapshotJson());
            storage.cleanupTempFiles();
            HostSecurityReportStorage.Stored stored = storage.write(attemptKey, pdf);
            // Read back once so pdf_sha256/size in the row are proven against the bytes on disk.
            storage.read(stored.fileKey(), stored.sizeBytes(), stored.sha256());
            if (!transactions.markReady(reportId, stored, LocalDateTime.now())) {
                storage.delete(attemptKey);
                return;
            }
            auditQuietly(actor, "SECURITY_REPORT_GENERATED", report,
                    "scan=" + report.getScanId() + ";version=" + report.getReportVersion()
                            + ";snapshotSha256=" + report.getSnapshotSha256()
                            + ";pdfSha256=" + stored.sha256() + ";size=" + stored.sizeBytes(),
                    clientIp, "success");
        } catch (Exception failure) {
            String error = failureMessage(failure);
            try {
                if (!transactions.markFailed(reportId, attemptKey, error)) return;
                storage.delete(attemptKey);
            } catch (RuntimeException markFailure) {
                log.warn("Cannot mark security report FAILED report={} class={}", reportId,
                        markFailure.getClass().getSimpleName());
            }
            auditQuietly(actor, "SECURITY_REPORT_RENDER_FAILED", report,
                    "scan=" + report.getScanId() + ";version=" + report.getReportVersion()
                            + ";error=" + error,
                    clientIp, "failure");
        }
    }

    private void auditQuietly(ActiveUser actor, String action, HostSecurityReport report,
                              String detail, String clientIp, String result) {
        try {
            audit.logSync(actor.id(), actor.username(), action, "host_security_report",
                    String.valueOf(report.getId()), detail, clientIp, result);
        } catch (RuntimeException failure) {
            // The report row already proves the render outcome; audit loss must not flip it.
            log.warn("Security report audit failed action={} report={}", action, report.getId());
        }
    }

    private static void requireActor(ActiveUser actor) {
        if (actor == null || actor.id() == null || actor.id() <= 0) {
            throw new BusinessException(401, "User authentication required");
        }
    }

    private static String failureMessage(Exception failure) {
        String message;
        if (failure instanceof ReportRenderException || failure instanceof BusinessException) {
            message = failure.getMessage();
        } else {
            String cause = failure.getMessage();
            message = failure.getClass().getSimpleName()
                    + (cause == null || cause.isBlank() ? "" : ": " + cause);
        }
        if (message == null || message.isBlank()) message = "REPORT_RENDER_FAILED";
        return message.length() <= MAX_ERROR ? message : message.substring(0, MAX_ERROR);
    }

    public record Download(String fileName, byte[] bytes) {
    }
}
