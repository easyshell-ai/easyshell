package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.common.time.StorageTime;
import com.easyshell.server.model.entity.AuditLog;
import com.easyshell.server.model.vo.AuditLogStatsVO;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.repository.AuditPages;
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

    private final AuditLogService auditLogService;
    private final AuditPages pages;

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
            @RequestParam(defaultValue = "20") int size, @RequestParam java.util.Map<String, String> params) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        PageRequest pageRequest = PageRequest.of(safePage, safeSize);

        var fromTime = StorageTime.parse(from);
        var toTime = StorageTime.parse(to);
        return R.ok(pages.search(userId, resourceType, action, result, keyword, fromTime, toTime, pageRequest, params));
    }
}
