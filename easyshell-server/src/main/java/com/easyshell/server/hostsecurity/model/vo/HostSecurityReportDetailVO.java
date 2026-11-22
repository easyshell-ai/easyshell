package com.easyshell.server.hostsecurity.model.vo;

import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.model.HostSecurityReportStatus;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;

/** Metadata plus the exact immutable snapshot that produced this report version. */
public record HostSecurityReportDetailVO(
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
        boolean downloadable,
        JsonNode snapshot) {

    public static HostSecurityReportDetailVO from(HostSecurityReport report, JsonNode snapshot) {
        HostSecurityReportVO summary = HostSecurityReportVO.from(report);
        return new HostSecurityReportDetailVO(summary.id(), summary.scanId(),
                summary.reportVersion(), summary.status(), summary.snapshotSha256(),
                summary.pdfSha256(), summary.mime(), summary.sizeBytes(),
                summary.rendererVersion(), summary.createdAt(), summary.generatedAt(),
                summary.lastError(), summary.downloadable(), snapshot);
    }
}
