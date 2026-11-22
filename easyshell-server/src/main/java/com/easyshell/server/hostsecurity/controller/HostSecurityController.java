package com.easyshell.server.hostsecurity.controller;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.hostsecurity.entity.HostSecurityFinding;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.easyshell.server.hostsecurity.model.HostSecurityScanStatus;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityFindingDispositionRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanCreateRequest;
import com.easyshell.server.hostsecurity.model.dto.HostSecurityScanFinishRequest;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingDetailVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityFindingPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityOverviewVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanPageVO;
import com.easyshell.server.hostsecurity.model.vo.HostSecurityScanVO;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.hostsecurity.service.HostSecurityFindingService;
import com.easyshell.server.hostsecurity.service.HostSecurityQueryService;
import com.easyshell.server.hostsecurity.service.HostSecurityScanService;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * Minimal H-1 host-security API. Every path-variable endpoint resolves the resource through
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

    public HostSecurityController(HostSecurityScanService scanService,
                                  HostSecurityFindingService findingService,
                                  HostSecurityQueryService queryService,
                                  HostSecurityAccess access) {
        this.scanService = scanService;
        this.findingService = findingService;
        this.queryService = queryService;
        this.access = access;
    }

    @PostMapping("/scans")
    public R<HostSecurityScanVO> createScan(@Valid @RequestBody HostSecurityScanCreateRequest request,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                            @CurrentUser ActiveUser actor,
                                            HttpServletRequest httpRequest) {
        HostSecurityScan scan = scanService.create(request, idempotencyKey, actor,
                httpRequest == null ? null : httpRequest.getRemoteAddr());
        return R.ok(queryService.scanDetail(scan));
    }

    @GetMapping("/scans")
    public R<HostSecurityScanPageVO> scans(@RequestParam(required = false) String status,
                                           @RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "20") int size,
                                           @CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.scans(status, page, size));
    }

    @GetMapping("/scans/{id}")
    public R<HostSecurityScanVO> scan(@PathVariable Long id, @CurrentUser ActiveUser actor) {
        HostSecurityScan scan = access.requireScan(id, actor);
        return R.ok(queryService.scanDetail(scan));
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
        return R.ok(queryService.scanDetail(scan));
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

    @GetMapping("/overview")
    public R<HostSecurityOverviewVO> overview(@CurrentUser ActiveUser actor) {
        access.requireUser(actor);
        return R.ok(queryService.overview());
    }
}
