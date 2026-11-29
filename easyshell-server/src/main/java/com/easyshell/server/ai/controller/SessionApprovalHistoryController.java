package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.SessionApprovalHistoryService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat/sessions/{sessionId}/approval-history")
@PreAuthorize("hasRole('USER')")
public class SessionApprovalHistoryController {
    private final SessionApprovalHistoryService history;
    private final LiteUserAccess users;

    public SessionApprovalHistoryController(SessionApprovalHistoryService history, LiteUserAccess users) {
        this.history = history;
        this.users = users;
    }

    @GetMapping
    public R<List<SessionApprovalHistoryService.ApprovalView>> list(@PathVariable String sessionId,
            Authentication auth) {
        return R.ok(history.list(sessionId, users.requireActive(auth).getId()));
    }
}
