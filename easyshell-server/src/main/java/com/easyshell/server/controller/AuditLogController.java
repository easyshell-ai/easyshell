package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.entity.AuditLog;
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

    private final AuditLogService auditLogService;

    @GetMapping("/list")
    @PreAuthorize("hasRole('USER')")
    public R<Page<AuditLog>> list(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String action,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        PageRequest pageRequest = PageRequest.of(safePage, safeSize);

        return R.ok(auditLogService.search(userId, resourceType, action, pageRequest));
    }
}
