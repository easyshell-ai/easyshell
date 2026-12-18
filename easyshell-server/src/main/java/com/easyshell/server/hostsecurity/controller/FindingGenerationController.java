package com.easyshell.server.hostsecurity.controller;

import com.easyshell.server.ai.service.AiChatSubmissionService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.hostsecurity.service.FindingGenerations;
import com.easyshell.server.hostsecurity.service.HostSecurityAccess;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.CurrentUser;
import com.easyshell.server.service.HostIdentityService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/security/findings/{findingId}/script-generations/{kind}")
@PreAuthorize("hasRole('USER')")
@RequiredArgsConstructor
public class FindingGenerationController {
    private final HostSecurityAccess access;
    private final HostIdentityService identities;
    private final AiChatSubmissionService submissions;
    private final FindingGenerations generations;

    @PostMapping
    public R<FindingGenerations.Outcome> submit(@PathVariable Long findingId, @PathVariable HostSecurityScriptKind kind,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @CurrentUser ActiveUser actor, HttpServletRequest request) {
        var ref = target(findingId, kind, actor);
        if (identities.activeGeneration(ref.agentId()).orElse(0) != ref.generation()) {
            throw BusinessException.coded(409, "TARGET_GENERATION_CHANGED");
        }
        return R.ok(generations.outcome(ref, submissions.submitGeneration(ref, key, request.getRemoteAddr())));
    }

    @GetMapping
    public R<FindingGenerations.Outcome> lookup(@PathVariable Long findingId, @PathVariable HostSecurityScriptKind kind,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, @CurrentUser ActiveUser actor) {
        var ref = target(findingId, kind, actor);
        return R.ok(generations.outcome(ref, submissions.lookupGeneration(ref.actorId(), key)));
    }

    private FindingScriptRef target(Long findingId, HostSecurityScriptKind kind, ActiveUser actor) {
        var finding = access.requireFinding(findingId, actor);
        return new FindingScriptRef(finding.getId(), finding.getAgentId(), finding.getGeneration(), kind, actor.id());
    }
}
