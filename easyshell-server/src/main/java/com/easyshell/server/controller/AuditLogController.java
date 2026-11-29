package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.model.vo.AuditLogStatsVO;
import com.easyshell.server.service.AuditLogService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/audit")
@RequiredArgsConstructor
public class AuditLogController {

    private static final int MAX_PAGE_SIZE = 200;

    private java.time.LocalDateTime parseTime(String value) {
        if (value == null || value.isBlank()) return null;
        try { return java.time.OffsetDateTime.parse(value).toLocalDateTime(); }
        catch (RuntimeException invalid) {
            try { return java.time.LocalDateTime.parse(value); }
            catch (RuntimeException ignored) { return null; }
        }
    }

    private final AuditLogService auditLogService;

    @GetMapping("/stats")
    @PreAuthorize("hasRole('USER')")
    public R<AuditLogStatsVO> stats() {
        return R.ok(auditLogService.stats());
    }

    @GetMapping("/list")
    @PreAuthorize("hasRole('USER')")
    public R<Page<AuditLog>> list(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        PageRequest pageRequest = PageRequest.of(safePage, safeSize);

        java.time.LocalDateTime fromTime = parseTime(from);
        java.time.LocalDateTime toTime = parseTime(to);
        return R.ok(auditLogService.searchAdvanced(userId, resourceType, action, result, keyword,
                fromTime, toTime, pageRequest));
    }
}
