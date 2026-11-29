package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;

import java.time.LocalDateTime;

/** Report metadata; snapshot JSON is only exposed by the detail projection. */
public record HostSecurityReportVO(
        Long id,
        Long scanId,
        int reportVersion,
        HostSecurityReportStatus status,
        String snapshotSha256,
        String pdfSha256,
        String mime,
        Long sizeBytes,
        String rendererVersion,
        LocalDateTime createdAt,
        LocalDateTime generatedAt,
        String lastError,
        boolean downloadable) {

    public static HostSecurityReportVO from(HostSecurityReport report) {
        boolean downloadable = report.getStatus() == HostSecurityReportStatus.READY
                && report.getFileKey() != null
                && report.getPdfSha256() != null
                && report.getSizeBytes() != null
                && report.getSizeBytes() > 0;
        return new HostSecurityReportVO(report.getId(), report.getScanId(), report.getReportVersion(),
                report.getStatus(), report.getSnapshotSha256(), report.getPdfSha256(),
                report.getMime(), report.getSizeBytes(), report.getRendererVersion(),
                report.getCreatedAt(), report.getGeneratedAt(), report.getLastError(), downloadable);
    }
}
