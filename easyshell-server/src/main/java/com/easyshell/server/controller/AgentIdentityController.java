package com.easyshell.server.controller;

import com.easyshell.server.common.result.R;
import com.easyshell.server.model.dto.AgentIdentityRequests.*;
import com.easyshell.server.model.vo.AgentRegisterVO;
import com.easyshell.server.service.AgentIdentityEnrollmentService;
import com.easyshell.server.service.AgentIdentityRateLimit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
public class AgentIdentityController {
    private final AgentIdentityEnrollmentService identities;
    private final AgentIdentityRateLimit limits;
    public AgentIdentityController(AgentIdentityEnrollmentService identities, AgentIdentityRateLimit limits) {
        this.identities = identities; this.limits = limits;
    }
    @PostMapping("/api/v1/hosts/{agentId}/identity/enrollment")
    public R<AgentIdentityEnrollmentService.EnrollmentResult> enroll(@PathVariable String agentId,
            @Valid @RequestBody Enrollment body, Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        protect(response); limits.acquire(agentId, request.getRemoteAddr());
        return R.ok(identities.enroll(agentId, body, auth, request.getRemoteAddr()));
    }
    @PostMapping("/api/v1/hosts/{agentId}/identity/recovery")
    public R<AgentIdentityEnrollmentService.RecoveryResult> recover(@PathVariable String agentId,
            @Valid @RequestBody Recovery body, Authentication auth, HttpServletRequest request, HttpServletResponse response) {
        protect(response); limits.acquire(agentId, request.getRemoteAddr());
        return R.ok(identities.recover(agentId, body, auth, request.getRemoteAddr()));
    }
    @PostMapping("/api/v1/agent/identity/bind")
    public R<Void> bind(@Valid @RequestBody Bind body, HttpServletRequest request, HttpServletResponse response) {
        protect(response); limits.acquire(body.agentId, request.getRemoteAddr()); identities.bind(body); return R.ok();
    }
    @PostMapping("/api/v1/agent/identity/challenge")
    public R<AgentIdentityEnrollmentService.ChallengeResult> challenge(@Valid @RequestBody Target body,
            HttpServletRequest request, HttpServletResponse response) {
        protect(response); limits.acquire(body.agentId, request.getRemoteAddr()); return R.ok(identities.challenge(body));
    }
    @PostMapping("/api/v1/agent/identity/authenticate")
    public R<AgentRegisterVO> authenticate(@Valid @RequestBody Proof body, HttpServletRequest request, HttpServletResponse response) {
        protect(response); limits.acquire(body.agentId, request.getRemoteAddr());
        return R.ok(identities.authenticate(body, request.getRemoteAddr()));
    }
    private static void protect(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store"); response.setHeader("Pragma", "no-cache");
    }
}
