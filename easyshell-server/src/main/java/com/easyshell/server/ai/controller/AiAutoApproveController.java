package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.AiAutoApproveService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Per-user frontend/backend auto-approval policy. */
@RestController
@RequestMapping("/api/v1/ai/auto-approve")
public class AiAutoApproveController {
    private final AiAutoApproveService service;
    private final LiteUserAccess users;

    public AiAutoApproveController(AiAutoApproveService service, LiteUserAccess users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<AiAutoApproveService.Policy> get(Authentication authentication) {
        return R.ok(service.get(users.requireActive(authentication).getId()));
    }

    @PutMapping
    @PreAuthorize("hasRole('USER')")
    public R<AiAutoApproveService.Policy> save(@RequestBody AiAutoApproveService.PolicyRequest request,
                                               Authentication authentication, HttpServletRequest http) {
        return R.ok(service.save(users.requireActive(authentication).getId(), request,
                http.getRemoteAddr()));
    }
}
