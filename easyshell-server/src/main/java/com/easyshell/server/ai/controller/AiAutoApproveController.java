package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.AiAutoApproveService;
import com.easyshell.server.ai.service.McpAutoApprovalPreference;
import com.easyshell.server.common.exception.BusinessException;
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
    private final McpAutoApprovalPreference mcp;

    public AiAutoApproveController(AiAutoApproveService service, LiteUserAccess users, McpAutoApprovalPreference mcp) {
        this.service = service;
        this.users = users;
        this.mcp = mcp;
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

    public record McpPolicy(Boolean enabled) { }

    @GetMapping("/external-mcp")
    @PreAuthorize("hasRole('USER')")
    public R<McpPolicy> getMcp(Authentication authentication) {
        return R.ok(new McpPolicy(mcp.enabled(users.requireActive(authentication).getId())));
    }

    @PutMapping("/external-mcp")
    @PreAuthorize("hasRole('USER')")
    public R<McpPolicy> saveMcp(@RequestBody McpPolicy request, Authentication authentication, HttpServletRequest http) {
        if (request.enabled() == null) throw new BusinessException(400, "MCP_AUTO_APPROVAL_SETTING_REQUIRED");
        return R.ok(new McpPolicy(mcp.save(users.requireActive(authentication).getId(), request.enabled(), http.getRemoteAddr())));
    }
}
