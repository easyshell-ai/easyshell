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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Personal policy for the specified conversation or investigation. */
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
    public R<AiAutoApproveService.Policy> get(@org.springframework.web.bind.annotation.RequestParam String sessionId,
                                              Authentication authentication) {
        return R.ok(service.get(users.requireActive(authentication).getId(), sessionId));
    }

    @PutMapping
    @PreAuthorize("hasRole('USER')")
    public R<AiAutoApproveService.Policy> save(@org.springframework.web.bind.annotation.RequestParam String sessionId,
                                               @RequestBody AiAutoApproveService.PolicyRequest request,
                                               Authentication authentication, HttpServletRequest http) {
        return R.ok(service.save(users.requireActive(authentication).getId(), sessionId, request,
                http.getRemoteAddr()));
    }

    public record Confirmation(String sessionId, String taskId, Long version) {}

    @PostMapping("/confirm")
    @PreAuthorize("hasRole('USER')")
    public R<Void> confirm(@RequestBody Confirmation request, Authentication authentication) {
        service.confirm(users.requireActive(authentication).getId(), request.sessionId(), request.taskId(), request.version());
        return R.ok();
    }

    public record McpPolicy(Boolean enabled, Long version) { }

    @GetMapping("/external-mcp")
    @PreAuthorize("hasRole('USER')")
    public R<McpAutoApprovalPreference.Policy> getMcp(@org.springframework.web.bind.annotation.RequestParam String sessionId,
                                                       Authentication authentication) {
        return R.ok(mcp.get(users.requireActive(authentication).getId(), sessionId));
    }

    @PutMapping("/external-mcp")
    @PreAuthorize("hasRole('USER')")
    public R<McpAutoApprovalPreference.Policy> saveMcp(@org.springframework.web.bind.annotation.RequestParam String sessionId,
                                                        @RequestBody McpPolicy request, Authentication authentication,
                                                        HttpServletRequest http) {
        if (request.enabled() == null) throw new BusinessException(400, "MCP_AUTO_APPROVAL_SETTING_REQUIRED");
        return R.ok(mcp.save(users.requireActive(authentication).getId(), sessionId,
                request.enabled(), request.version(), http.getRemoteAddr()));
    }
}
