package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ShellInvocationService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat/sessions/{sessionId}/shell-invocations")
@PreAuthorize("hasRole('USER')")
public class ShellInvocationController {
    private final ShellInvocationService invocations;
    private final LiteUserAccess users;

    public ShellInvocationController(ShellInvocationService invocations, LiteUserAccess users) {
        this.invocations = invocations;
        this.users = users;
    }

    @GetMapping
    public R<List<ShellInvocationService.InvocationView>> list(@PathVariable String sessionId, Authentication auth) {
        return R.ok(invocations.list(sessionId, users.requireActive(auth).getId()));
    }
}
