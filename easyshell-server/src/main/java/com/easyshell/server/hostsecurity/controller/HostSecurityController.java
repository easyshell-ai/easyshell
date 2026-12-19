package com.easyshell.server.hostsecurity.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityReport;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingDispositionRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityReportCreateRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanFinishRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptExecuteRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptFetchRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScriptVersionCreateRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityOverviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityReportVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptAttemptVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptExecutionVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptFetchVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptPreviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScriptVersionVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityVulnerabilityVO;
import com.easyshell.server.hostsecurity.report.HostSecurityReportService;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.hostsecurity.service.HostSecurityScriptService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * H-1/H-2 host-security API. Every path-variable endpoint resolves the resource through
 * {@link HostSecurityAccess}; all active accounts have the same business capabilities.
 */
@RestController
@RequestMapping("/api/v1/security")
@PreAuthorize("hasRole('USER')")
public class HostSecurityController {

    private final HostSecurityScanService scanService;
    private final HostSecurityFindingService findingService;
    private final HostSecurityQueryService queryService;
    private final HostSecurityAccess access;
    private final HostSecurityScriptService scriptService;
    private final HostSecurityReportService reportService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.hostsecurity.service.HostSecurityEditHistory editHistory;

    public HostSecurityController(HostSecurityScanService scanService,
                                  HostSecurityFindingService findingService,
                                  HostSecurityQueryService queryService,
                                  HostSecurityAccess access,
                                  HostSecurityScriptService scriptService,
                                  HostSecurityReportService reportService) {
        this.scanService = scanService;
        this.findingService = findingService;
        this.queryService = queryService;
        this.access = access;
        this.scriptService = scriptService;
        this.reportService = reportService;
    }

    @PostMapping("/scans")
    public R<HostSecurityScanVO> createScan(@Valid @RequestBody HostSecurityScanCreateRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                            @RequestHeader(value = "X-Chat-Draft", required = false) String draftId,
                                            @RequestHeader(value = "X-Chat-Draft-Version", required = false) String draftVersion,
                                            @CurrentUser ActiveUser actor,
                                            HttpServletRequest httpRequest) {
        HostSecurityScan scan = scanService.create(request, idempotencyKey, actor,
                httpRequest.getRemoteAddr(), draftId, version(draftVersion));
        return R.ok(queryService.scanDetail(scan, actor.id()));
    }

    private static Long version(String value) {
        if (value == null) return null;
        try {
            if (value.matches("[0-9]{1,19}")) return Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            // An invalid version must not become a page submission.
        }
        throw new BusinessException(400, "INVALID_DRAFT_VERSION");
    }

    @GetMapping("/scans/submission/{key}")
    public R<HostSecurityScanVO> submitted(@PathVariable String key, @CurrentUser ActiveUser actor) {
        return R.ok(queryService.scanDetail(scanService.submitted(key, actor), actor.id()));
    }

    @GetMapping("/scans")
    public R<HostSecurityScanPageVO> scans(@RequestParam(required = false) String status,
                                           @RequestParam(required = false) Boolean active,
                                           @RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "20") int size,
                                           @CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.scans(status, active, page, size, actor.id()));
    }

    @GetMapping("/scans/{id}")
    public R<HostSecurityScanVO> scan(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        HostSecurityScan scan = access.requireScan(id, actor);
        return R.ok(queryService.scanDetail(scan, actor.id()));
    }

    @GetMapping("/scans/{id}/edits")
    public R<List<com.easyshell.server.hostsecurity.service.HostSecurityEditHistory.Entry>> edits(
            @PathVariable Long id, @RequestParam(required = false) Long beforeId, @CurrentUser ActiveUser actor) {
        access.requireScan(id, actor);
        return R.ok(editHistory.list(id, beforeId == null ? Long.MAX_VALUE : beforeId, 25));
    }

    @PostMapping("/scans/{id}/start")
    public R<HostSecurityScanVO> startScan(@PathVariable Long id,
                                           @CurrentUser ActiveUser actor,
                                           HttpServletRequest httpRequest) {
        access.requireScan(id, actor);
        HostSecurityScan scan = scanService.start(id, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return R.ok(queryService.scanDetail(scan, actor.id()));
    }

    @PostMapping("/scans/{id}/stop")
    public R<HostSecurityScanVO> stopScan(@PathVariable Long id,
                                          @CurrentUser ActiveUser actor,
                                          HttpServletRequest httpRequest) {
        access.requireScan(id, actor);
        HostSecurityScan scan = scanService.stop(id, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return R.ok(queryService.scanDetail(scan, actor.id()));
    }

    public record ResumeScan(@jakarta.validation.constraints.NotBlank
                             @jakarta.validation.constraints.Size(max = 64) String expectedRunId) {}

    @PostMapping("/scans/{id}/resume")
    public R<HostSecurityScanVO> resumeScan(@PathVariable Long id, @Valid @RequestBody ResumeScan request,
                                            @CurrentUser ActiveUser actor, HttpServletRequest httpRequest) {
        access.requireScan(id, actor);
        return R.ok(queryService.scanDetail(scanService.resume(id, request.expectedRunId(), actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr()), actor.id()));
    }

    @PostMapping("/scans/{id}/finish")
    public R<HostSecurityScanVO> finish(@PathVariable Long id,
                                        @Valid @RequestBody HostSecurityScanFinishRequest request,
                                        @CurrentUser ActiveUser actor,
                                        HttpServletRequest httpRequest) {
        access.requireScan(id, actor);
        HostSecurityScanStatus status;
        try {
            status = HostSecurityScanStatus.valueOf(request.getStatus().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException invalid) {
            throw new BusinessException(400, "Unsupported finish status");
        }
        HostSecurityScan scan = scanService.finish(id, actor, status,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return R.ok(queryService.scanDetail(scan, actor.id()));
    }

    @GetMapping("/vulnerabilities")
    public R<List<HostSecurityVulnerabilityVO>> vulnerabilities(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String severity,
            @RequestParam(defaultValue = "100") int limit,
            @CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.vulnerabilities(keyword, severity, limit));
    }

    @GetMapping("/findings")
    public R<HostSecurityFindingPageVO> findings(@RequestParam(required = false) String severity,
                                                 @RequestParam(required = false) String status,
                                                 @RequestParam(required = false) String host,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(required = false) Long scanId,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 @CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.findings(severity, status, host, keyword, scanId, page, size));
    }

    @GetMapping("/findings/{id}")
    public R<HostSecurityFindingDetailVO> finding(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        HostSecurityFinding finding = access.requireFinding(id, actor);
        return R.ok(queryService.findingDetail(finding));
    }

    @PostMapping("/findings/{id}/disposition")
    public R<HostSecurityFindingDetailVO> dispose(@PathVariable Long id,
                                                  @Valid @RequestBody HostSecurityFindingDispositionRequest request,
                                                  @CurrentUser ActiveUser actor,
                                                  HttpServletRequest httpRequest) {
        access.requireFinding(id, actor);
        HostSecurityFinding finding = findingService.dispose(id, request, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return R.ok(queryService.findingDetail(finding));
    }

    @PostMapping("/findings/{id}/script-versions/fetch")
    public R<HostSecurityScriptFetchVO> fetchScriptContent(
            @PathVariable Long id,
            @Valid @RequestBody HostSecurityScriptFetchRequest request,
            org.springframework.validation.BindingResult validation,
            @CurrentUser ActiveUser actor) {
        access.requireFinding(id, actor);
        if (validation.hasErrors()) throw BusinessException.coded(400, "WEB_FETCH_INVALID_URL");
        return R.ok(scriptService.fetchContent(id, request));
    }

    @PostMapping("/findings/{id}/script-versions")
    public R<HostSecurityScriptVersionVO> createScriptVersion(
            @PathVariable Long id,
            @Valid @RequestBody HostSecurityScriptVersionCreateRequest request,
            @CurrentUser ActiveUser actor,
            HttpServletRequest httpRequest) {
        access.requireFinding(id, actor);
        return R.ok(scriptService.createVersion(id, request, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr()));
    }

    @GetMapping("/findings/{id}/script-versions")
    public R<List<HostSecurityScriptVersionVO>> scriptVersions(
            @PathVariable Long id, @CurrentUser ActiveUser actor) {
        access.requireFinding(id, actor);
        return R.ok(scriptService.versions(id));
    }

    @GetMapping("/findings/{id}/script-versions/{versionId}/preview")
    public R<HostSecurityScriptPreviewVO> previewScriptVersion(
            @PathVariable Long id, @PathVariable Long versionId, @CurrentUser ActiveUser actor) {
        access.requireFinding(id, actor);
        access.requireScriptVersion(id, versionId, actor);
        return R.ok(scriptService.preview(id, versionId));
    }

    @PostMapping("/findings/{id}/script-versions/{versionId}/execute")
    public R<HostSecurityScriptExecutionVO> executeScriptVersion(
            @PathVariable Long id,
            @PathVariable Long versionId,
            @Valid @RequestBody(required = false) HostSecurityScriptExecuteRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @CurrentUser ActiveUser actor,
            HttpServletRequest httpRequest) {
        access.requireFinding(id, actor);
        access.requireScriptVersion(id, versionId, actor);
        return R.ok(scriptService.execute(id, versionId, request, idempotencyKey, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr()));
    }

    @GetMapping("/findings/{id}/attempts")
    public R<HostSecurityScriptAttemptPageVO> scriptAttempts(
            @PathVariable Long id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @CurrentUser ActiveUser actor) {
        access.requireFinding(id, actor);
        return R.ok(scriptService.attempts(id, page, size));
    }

    @GetMapping("/findings/{id}/attempts/{attemptId}")
    public R<HostSecurityScriptAttemptVO> scriptAttempt(
            @PathVariable Long id, @PathVariable Long attemptId, @CurrentUser ActiveUser actor) {
        access.requireFinding(id, actor);
        access.requireAttempt(id, attemptId, actor);
        return R.ok(scriptService.attempt(id, attemptId));
    }

    @PostMapping("/scans/{id}/reports")
    public R<HostSecurityReportVO> generateReport(
            @PathVariable Long id,
            @RequestBody(required = false) HostSecurityReportCreateRequest request,
            @CurrentUser ActiveUser actor,
            HttpServletRequest httpRequest) {
        HostSecurityScan scan = access.requireScan(id, actor);
        HostSecurityReport report = reportService.generate(scan, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr(),
                request != null && request.supplementRequested());
        return R.ok(HostSecurityReportVO.from(report));
    }

    @GetMapping("/scans/{id}/reports")
    public R<List<HostSecurityReportVO>> reports(@PathVariable Long id,
                                                 @CurrentUser ActiveUser actor) {
        access.requireScan(id, actor);
        return R.ok(reportService.list(id));
    }

    @GetMapping("/reports/{id}")
    public R<HostSecurityReportDetailVO> report(@PathVariable Long id,
                                                @CurrentUser ActiveUser actor) {
        HostSecurityReport report = access.requireReport(id, actor);
        return R.ok(reportService.detail(report));
    }

    @GetMapping("/reports/{id}/download")
    public ResponseEntity<Resource> downloadReport(@PathVariable Long id,
                                                   @CurrentUser ActiveUser actor,
                                                   HttpServletRequest httpRequest) {
        HostSecurityReport report = access.requireReport(id, actor);
        HostSecurityReportService.Download download = reportService.download(report, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(download.bytes().length)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(download.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(new ByteArrayResource(download.bytes()));
    }

    @GetMapping("/overview")
    public R<HostSecurityOverviewVO> overview(@CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.overview());
    }
}
