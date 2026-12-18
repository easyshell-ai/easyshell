package com.easyshell.server.hostsecurity;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshot;
import com.easyshell.server.hostsecurity.report.HostSecurityReportSnapshotBuilder;
import com.easyshell.server.hostsecurity.report.HostSecurityReportTransactionService;
import com.easyshell.server.hostsecurity.repository.HostSecurityFindingRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityObservationRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityReportRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityScanTargetRepository;
import com.easyshell.server.hostsecurity.repository.HostSecurityStateEventRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("H-4 report version allocation — one row per content state, supplement increments")
class HostSecurityReportTransactionServiceTest {

    private final HostSecurityScanRepository scans = mock(HostSecurityScanRepository.class);
    private final HostSecurityScanTargetRepository targets = mock(HostSecurityScanTargetRepository.class);
    private final HostSecurityFindingRepository findings = mock(HostSecurityFindingRepository.class);
    private final HostSecurityObservationRepository observations = mock(HostSecurityObservationRepository.class);
    private final HostSecurityStateEventRepository stateEvents = mock(HostSecurityStateEventRepository.class);
    private final HostSecurityReportRepository reports = mock(HostSecurityReportRepository.class);
    private final HostSecurityReportSnapshotBuilder snapshots = mock(HostSecurityReportSnapshotBuilder.class);
    private final HostSecurityReportTransactionService service = new HostSecurityReportTransactionService(
            scans, targets, findings, observations, stateEvents, reports, snapshots);

    @Test
    @DisplayName("the first report is version 1 and leaves the scan status untouched")
    void firstReportIsVersionOne() {
        HostSecurityScan scan = scan(42L);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of());
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.empty());
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new HostSecurityReportSnapshot("{\"report\":{\"version\":1}}",
                        "full-1", "source-1"));
        when(reports.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        HostSecurityReport report = service.prepare(42L, 7L);

        assertThat(report.getReportVersion()).isEqualTo(1);
        assertThat(report.getStatus()).isEqualTo(HostSecurityReportStatus.PENDING);
        assertThat(report.getSnapshotSha256()).isEqualTo("full-1");
        assertThat(report.getRendererVersion())
                .isEqualTo(HostSecurityReportSnapshotBuilder.RENDERER_VERSION);
        verify(scans).updateLatestReportState(42L, 1, "PENDING");
        assertThat(scan.getStatus()).isEqualTo(com.easyshell.server.hostsecurity.model
                .HostSecurityScanStatus.COMPLETED);
    }

    @Test
    @DisplayName("unchanged content reuses the latest READY report without a new version")
    void unchangedContentReusesReport() {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport ready = report(10L, 1, HostSecurityReportStatus.READY, "{\"report\":{}}");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of());
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.of(ready));
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new HostSecurityReportSnapshot("{}", "full", "source-same"));
        when(snapshots.sourceSha256(ready.getSnapshotJson())).thenReturn("source-same");

        HostSecurityReport result = service.prepare(42L, 7L);

        assertThat(result).isSameAs(ready);
        verify(reports, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("changed observations create version N+1 and keep the old row addressable")
    void changedContentCreatesSupplement() {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport ready = report(10L, 1, HostSecurityReportStatus.READY, "{\"report\":{}}");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of(100L));
        when(findings.findAllById(List.of(100L))).thenReturn(List.of(new HostSecurityFinding()));
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.of(ready));
        when(snapshots.sourceSha256(ready.getSnapshotJson())).thenReturn("source-old");
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenAnswer(invocation -> {
                    int version = invocation.getArgument(6, Integer.class);
                    return new HostSecurityReportSnapshot("{\"report\":{\"version\":" + version + "}}",
                            "full-" + version, version == 1 ? "source-new" : "source-v2");
                });
        when(reports.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        HostSecurityReport result = service.prepare(42L, 7L);

        assertThat(result.getReportVersion()).isEqualTo(2);
        assertThat(result.getSnapshotSha256()).isEqualTo("full-2");
        verify(observations).findReportObservations(42L, List.of(100L));
        verify(stateEvents).findReportEvents(List.of(100L));
        verify(observations, never()).findByFindingIdOrderByReceivedAtDescIdDesc(any());
        ArgumentCaptor<HostSecurityReport> inserted = ArgumentCaptor.forClass(HostSecurityReport.class);
        verify(reports).saveAndFlush(inserted.capture());
        assertThat(inserted.getValue().getSnapshotJson()).contains("\"version\":2");
        assertThat(ready.getReportVersion()).isEqualTo(1);
        assertThat(ready.getSnapshotSha256()).isEqualTo("full-1");
    }

    @Test
    @DisplayName("an explicit supplement creates a new version even when content is unchanged")
    void explicitSupplementCreatesNewVersion() {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport ready = report(10L, 1, HostSecurityReportStatus.READY, "{\"report\":{}}");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of());
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.of(ready));
        when(snapshots.sourceSha256(ready.getSnapshotJson())).thenReturn("source-same");
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenAnswer(invocation -> {
                    int version = invocation.getArgument(6, Integer.class);
                    return new HostSecurityReportSnapshot("{\"report\":{\"version\":" + version + "}}",
                            "full-" + version, "source-same");
                });
        when(reports.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        HostSecurityReport result = service.prepare(42L, 7L, true);

        assertThat(result.getReportVersion()).isEqualTo(2);
        assertThat(result.getSnapshotSha256()).isEqualTo("full-2");
    }

    @Test
    @DisplayName("a FAILED row with unchanged content is returned for an in-place render retry")
    void failedRowIsRetriedInPlace() {
        HostSecurityScan scan = scan(42L);
        HostSecurityReport failed = report(10L, 1, HostSecurityReportStatus.FAILED,
                "{\"report\":{}}");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of());
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.of(failed));
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new HostSecurityReportSnapshot("{}", "full", "source-same"));
        when(snapshots.sourceSha256(failed.getSnapshotJson())).thenReturn("source-same");

        HostSecurityReport result = service.prepare(42L, 7L);

        assertThat(result).isSameAs(failed);
        assertThat(result.getStatus()).isEqualTo(HostSecurityReportStatus.FAILED);
        verify(reports, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("a failed terminal investigation can produce a status report without an AI summary")
    void failedTerminalScanCanProduceStatusReport() {
        HostSecurityScan scan = scan(42L);
        scan.setStatus(com.easyshell.server.hostsecurity.model.HostSecurityScanStatus.FAILED);
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(targets.findByScanId(42L)).thenReturn(List.of());
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of());
        when(reports.findFirstByScanIdOrderByReportVersionDesc(42L)).thenReturn(Optional.empty());
        when(snapshots.build(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new HostSecurityReportSnapshot("{\"report\":{\"version\":1}}",
                        "full-1", "source-1"));
        when(reports.saveAndFlush(any())).thenAnswer(invocation -> invocation.getArgument(0));

        HostSecurityReport report = service.prepare(42L, 7L);

        assertThat(report).isNotNull();
        assertThat(scan.getStatus()).isEqualTo(
                com.easyshell.server.hostsecurity.model.HostSecurityScanStatus.FAILED);
    }

    @Test
    @DisplayName("a non-terminal investigation cannot produce a downloadable report")
    void runningScanCannotProduceReport() {
        HostSecurityScan scan = scan(42L);
        scan.setStatus(com.easyshell.server.hostsecurity.model.HostSecurityScanStatus.RUNNING);
        scan.setStartedAt(LocalDateTime.now());
        scan.setAiRunId("run-42");
        when(scans.lockById(42L)).thenReturn(Optional.of(scan));
        when(observations.findFindingIdsByScanId(42L)).thenReturn(List.of(100L));

        assertThatThrownBy(() -> service.prepare(42L, 7L))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getMessage()).contains("SCAN_NOT_TERMINAL");
                });
        verify(observations, never()).findReportObservations(any(), any());
        verifyNoInteractions(findings, stateEvents, snapshots, reports);
    }

    @Test
    @DisplayName("a missing scan is 404 before any report work")
    void missingScanIs404() {
        when(scans.lockById(99L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.prepare(99L, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getCode()).isEqualTo(404));
    }

    private static HostSecurityScan scan(long id) {
        HostSecurityScan scan = new HostSecurityScan();
        scan.setId(id);
        scan.setStatus(com.easyshell.server.hostsecurity.model.HostSecurityScanStatus.COMPLETED);
        return scan;
    }

    private static HostSecurityReport report(long id, int version,
                                             HostSecurityReportStatus status, String json) {
        HostSecurityReport report = new HostSecurityReport();
        report.setId(id);
        report.setScanId(42L);
        report.setReportVersion(version);
        report.setSnapshotJson(json);
        report.setSnapshotSha256("full-" + version);
        report.setStatus(status);
        report.setRendererVersion("h4-pdfbox-2.0.37-1");
        report.setMime("application/pdf");
        report.setCreatedAt(LocalDateTime.of(2026, 11, 22, 10, 0));
        return report;
    }
}
