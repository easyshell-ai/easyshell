package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.WorkspaceStatusService;
import com.easyshell.server.common.result.R;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class WorkspaceStatusController {
    private final WorkspaceStatusService status;

    @GetMapping("/api/v1/ai/workspace/status")
    public ResponseEntity<R<WorkspaceStatusService.Snapshot>> snapshot(Authentication authentication) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(R.ok(status.snapshot(authentication)));
    }
}
