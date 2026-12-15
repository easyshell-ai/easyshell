package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.report.HostSecurityPdfRenderer;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.report.HostSecurityReportStorage;
import com.easyshell.server.hostsecurity.report.HostSecurityReportTransactionService;
import com.easyshell.server.hostsecurity.report.ReportRenderException;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.service.AuditLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("H-4 report service — idempotent reuse, retry, no rescan and audited download")
class HostSecurityReportServiceTest {

    private static final String ATTEMPT_KEY = "scan-42-v1-" + "a".repeat(32) + ".pdf";
    private final HostSecurityReportTransactionService transactions =
            mock(HostSecurityReportTransactionService.class);
    private final HostSecurityReportRepository reports = mock(HostSecurityReportRepository.class);
    private final HostSecurityPdfRenderer renderer = mock(HostSecurityPdfRenderer.class);
    private final HostSecurityReportStorage storage = mock(HostSecurityReportStorage.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final ActiveUser actor = new ActiveUser(7L, "alice");
    private final HostSecurityReportService service = new HostSecurityReportService(
            transactions, reports, renderer, storage, audit, new ObjectMapper());

    @Test
    @DisplayName("an existing READY report is returned without rendering again")
    void readyReportIsReused() {
        HostSecurityReport ready = report(10L, HostSecurityReportStatus.READY);
        when(transactions.prepare(42L, 7L, false)).thenReturn(ready);

        HostSecurityReport result = service.generate(scan(42L), actor, "127.0.0.1");

        assertThat(result).isSameAs(ready);
        verifyNoInteractions(renderer);
        verify(transactions, never()).claimRender(anyLong());
    }

    @Test
    @DisplayName("a PENDING snapshot is rendered once, verified and marked READY")
    void pendingReportIsRendered() throws Exception {
        byte[] pdf = "%PDF-1.7 report".getBytes(StandardCharsets.UTF_8);
        HostSecurityReport pending = report(10L, HostSecurityReportStatus.PENDING);
        HostSecurityReport claimed = report(10L, HostSecurityReportStatus.RENDERING);
        claimed.setFileKey(ATTEMPT_KEY);
        HostSecurityReport ready = report(10L, HostSecurityReportStatus.READY);
        ready.setFileKey(ATTEMPT_KEY);
        ready.setPdfSha256("b".repeat(64));
        ready.setSizeBytes((long) pdf.length);
        var stored = new HostSecurityReportStorage.Stored(ATTEMPT_KEY, pdf.length, "b".repeat(64));
        when(transactions.prepare(42L, 7L, false)).thenReturn(pending);
        when(transactions.claimRender(10L)).thenReturn(Optional.of(claimed));
        when(reports.findById(10L)).thenReturn(Optional.of(ready));
        when(renderer.render(pending.getSnapshotJson())).thenReturn(pdf);
        when(storage.write(ATTEMPT_KEY, pdf)).thenReturn(stored);
        when(storage.read(ATTEMPT_KEY, stored.sizeBytes(), stored.sha256())).thenReturn(pdf);
        when(transactions.markReady(eq(10L), eq(stored), any(LocalDateTime.class))).thenReturn(true);

        HostSecurityReport result = service.generate(scan(42L), actor, "127.0.0.1");

        assertThat(result.getStatus()).isEqualTo(HostSecurityReportStatus.READY);
        verify(renderer).render(pending.getSnapshotJson());
        verify(transactions).markReady(eq(10L), eq(stored), any(LocalDateTime.class));
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_REPORT_GENERATED"),
                eq("host_security_report"), eq("10"), org.mockito.ArgumentMatchers.contains("pdfSha256="),
                eq("127.0.0.1"), eq("success"));
        verify(transactions, never()).markFailed(anyLong(), any(), any());
    }

    @Test
    @DisplayName("a renderer that loses ownership discards only its own file and reports no success")
    void supersededRendererDoesNotPublish() throws Exception {
        HostSecurityReport claimed = report(10L, HostSecurityReportStatus.RENDERING);
        claimed.setFileKey(ATTEMPT_KEY);
        HostSecurityReport winner = report(10L, HostSecurityReportStatus.READY);
        winner.setFileKey("scan-42-v1-" + "b".repeat(32) + ".pdf");
        byte[] stale = new byte[]{1, 2};
        var stored = new HostSecurityReportStorage.Stored(ATTEMPT_KEY, stale.length, "c".repeat(64));
        when(transactions.prepare(42L, 7L, false)).thenReturn(report(10L, HostSecurityReportStatus.PENDING));
        when(transactions.claimRender(10L)).thenReturn(Optional.of(claimed));
        when(renderer.render(claimed.getSnapshotJson())).thenReturn(stale);
        when(storage.write(ATTEMPT_KEY, stale)).thenReturn(stored);
        when(transactions.markReady(eq(10L), eq(stored), any(LocalDateTime.class))).thenReturn(false);
        when(reports.findById(10L)).thenReturn(Optional.of(winner));

        assertThat(service.generate(scan(42L), actor, "127.0.0.1")).isSameAs(winner);
        verify(storage).delete(ATTEMPT_KEY);
        verify(storage, never()).delete(winner.getFileKey());
        verify(transactions, never()).markFailed(anyLong(), any(), any());
        verifyNoInteractions(audit);
    }

    @Test
    @DisplayName("a font failure marks the report FAILED, keeps the scan untouched and allows retry")
    void fontFailureMarksFailedAndRetries() throws Exception {
        HostSecurityReport failed = report(10L, HostSecurityReportStatus.FAILED);
        failed.setLastError("FONT_MISSING: cannot read report font");
        HostSecurityReport claimed = report(10L, HostSecurityReportStatus.RENDERING);
        claimed.setFileKey(ATTEMPT_KEY);
        when(transactions.prepare(42L, 7L, false)).thenReturn(report(10L, HostSecurityReportStatus.FAILED));
        when(transactions.claimRender(10L)).thenReturn(Optional.of(claimed));
        when(transactions.markFailed(eq(10L), eq(ATTEMPT_KEY), any())).thenReturn(true);
        when(reports.findById(10L)).thenReturn(Optional.of(failed));
        when(renderer.render(any())).thenThrow(new ReportRenderException(
                "FONT_MISSING: cannot read report font /missing.ttc"));

        HostSecurityReport result = service.generate(scan(42L), actor, "127.0.0.1");

        assertThat(result.getStatus()).isEqualTo(HostSecurityReportStatus.FAILED);
        assertThat(result.getLastError()).startsWith("FONT_MISSING");
        verify(transactions).markFailed(eq(10L), eq(ATTEMPT_KEY),
                org.mockito.ArgumentMatchers.startsWith("FONT_MISSING"));
        verify(transactions, never()).markReady(anyLong(), any(), any());
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_REPORT_RENDER_FAILED"),
                eq("host_security_report"), eq("10"), org.mockito.ArgumentMatchers.contains("FONT_MISSING"),
                eq("127.0.0.1"), eq("failure"));
    }

    @Test
    @DisplayName("concurrent generation claims one renderer; the second caller does not render")
    void claimLostDoesNotRender() throws Exception {
        HostSecurityReport pending = report(10L, HostSecurityReportStatus.PENDING);
        when(transactions.prepare(42L, 7L, false)).thenReturn(pending);
        when(transactions.claimRender(10L)).thenReturn(Optional.empty());
        when(reports.findById(10L)).thenReturn(Optional.of(pending));

        HostSecurityReport result = service.generate(scan(42L), actor, "127.0.0.1");

        assertThat(result.getStatus()).isEqualTo(HostSecurityReportStatus.PENDING);
        verifyNoInteractions(renderer);
        verify(storage, never()).write(any(), any());
    }

    @Test
    @DisplayName("download verifies the file, audits SECURITY_REPORT_DOWNLOAD and returns PDF bytes")
    void downloadAuditsAndReturnsBytes() throws Exception {
        byte[] pdf = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
        HostSecurityReport ready = report(10L, HostSecurityReportStatus.READY);
        ready.setFileKey("scan-42-v1.pdf");
        ready.setPdfSha256("c".repeat(64));
        ready.setSizeBytes((long) pdf.length);
        when(storage.read("scan-42-v1.pdf", pdf.length, "c".repeat(64))).thenReturn(pdf);

        HostSecurityReportService.Download download = service.download(ready, actor, "127.0.0.1");

        assertThat(download.bytes()).isEqualTo(pdf);
        assertThat(download.fileName()).isEqualTo("security-report-42-v1.pdf");
        verify(audit).logSync(eq(7L), eq("alice"), eq("SECURITY_REPORT_DOWNLOAD"),
                eq("host_security_report"), eq("10"),
                org.mockito.ArgumentMatchers.contains("scan=42;version=1;pdfSha256="),
                eq("127.0.0.1"), eq("success"));
    }

    @Test
    @DisplayName("an audit failure prevents the download from returning bytes")
    void auditFailureBlocksDownload() throws Exception {
        byte[] pdf = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
        HostSecurityReport ready = report(10L, HostSecurityReportStatus.READY);
        ready.setFileKey("scan-42-v1.pdf");
        ready.setPdfSha256("c".repeat(64));
        ready.setSizeBytes((long) pdf.length);
        when(storage.read("scan-42-v1.pdf", pdf.length, "c".repeat(64))).thenReturn(pdf);
        org.mockito.Mockito.doThrow(new IllegalStateException("audit unavailable"))
                .when(audit).logSync(any(), any(), any(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> service.download(ready, actor, "127.0.0.1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a non-READY report cannot be downloaded and a missing row is 404")
    void downloadRequiresReady() {
        HostSecurityReport pending = report(10L, HostSecurityReportStatus.PENDING);
        assertThatThrownBy(() -> service.download(pending, actor, "127.0.0.1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> service.download(null, actor, "127.0.0.1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(404));
        verifyNoInteractions(audit, storage);
    }

    @Test
    @DisplayName("detail exposes the immutable snapshot and list is newest version first")
    void detailAndList() {
        HostSecurityReport version2 = report(11L, HostSecurityReportStatus.READY);
        version2.setReportVersion(2);
        version2.setFileKey("scan-42-v2.pdf");
        version2.setPdfSha256("b".repeat(64));
        version2.setSizeBytes(100L);
        version2.setSnapshotJson("{\"schemaVersion\":1,\"report\":{\"version\":2},"
                + "\"scan\":{\"id\":42},\"summary\":{},\"targets\":[],\"findings\":[],"
                + "\"limitations\":[]}");
        version2.setSnapshotSha256(
                com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder
                        .sha256(version2.getSnapshotJson()));
        HostSecurityReport version1 = report(10L, HostSecurityReportStatus.READY);
        when(reports.findByScanIdOrderByReportVersionDesc(42L)).thenReturn(List.of(version2, version1));

        var list = service.list(42L);
        assertThat(list).extracting("reportVersion").containsExactly(2, 1);

        var detail = service.detail(version2);
        assertThat(detail.id()).isEqualTo(11L);
        assertThat(detail.snapshot().path("report").path("version").asInt()).isEqualTo(2);
        assertThat(detail.downloadable()).isTrue();
    }

    private static HostSecurityScan scan(long id) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setStatus(HostSecurityScanStatus.COMPLETED);
        scan.setActorUserId(7L);
        return scan;
    }

    private static HostSecurityReport report(long id, HostSecurityReportStatus status) {
        HostSecurityReport report = new HostSecurityReport();
        report.setId(id);
        report.setScanId(42L);
        report.setReportVersion(1);
        report.setStatus(status);
        report.setSnapshotJson("{\"schemaVersion\":1,\"report\":{\"version\":1},"
                + "\"scan\":{\"id\":42},\"summary\":{},\"targets\":[],\"findings\":[],"
                + "\"limitations\":[]}");
        report.setSnapshotSha256(
                com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder
                        .sha256(report.getSnapshotJson()));
        report.setRendererVersion("h4-pdfbox-2.0.37-1");
        report.setMime("application/pdf");
        report.setCreatedAt(LocalDateTime.now());
        return report;
    }
}
