package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.vo.AiChatSessionDetailVO;
import com.easyshell.server.ai.model.vo.AiChatSessionVO;
import com.easyshell.server.ai.model.vo.ResourceAgentVO;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ResourceSessionService;
import com.easyshell.server.common.result.R;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai")
@RequiredArgsConstructor
public class ResourceAgentController {
    private final ResourceAgentService resources;
    private final ResourceSessionService sessions;

    public record ResolveRequest(ResourceType resourceType, String resourceId) { }
    public record CreateSessionRequest(String title) { }

    @PostMapping("/resource-agents/resolve")
    public R<ResourceAgentVO> resolve(@RequestBody ResolveRequest body, Authentication authentication,
                                      HttpServletRequest request) {
        return R.ok(ResourceAgentVO.from(resources.resolveOrCreate(body.resourceType(), body.resourceId(),
                authentication, request.getRemoteAddr())));
    }

    @GetMapping("/resource-agents/{resourceAgentId}")
    public R<ResourceAgentVO> read(@PathVariable String resourceAgentId, Authentication authentication,
                                   HttpServletRequest request) {
        return R.ok(ResourceAgentVO.from(resources.read(resourceAgentId, authentication, request.getRemoteAddr())));
    }

    @PostMapping("/resource-agents/{resourceAgentId}/sessions")
    public R<AiChatSessionDetailVO> createSession(@PathVariable String resourceAgentId,
                                                 @RequestBody CreateSessionRequest body,
                                                 Authentication authentication, HttpServletRequest request) {
        return R.ok(sessions.create(resourceAgentId, body.title(), authentication, request.getRemoteAddr()));
    }

    @GetMapping("/resource-agents/{resourceAgentId}/sessions")
    public R<List<AiChatSessionVO>> listSessions(@PathVariable String resourceAgentId, Authentication authentication,
                                               HttpServletRequest request) {
        return R.ok(sessions.list(resourceAgentId, authentication, request.getRemoteAddr()));
    }

    @GetMapping("/chat/sessions/{sessionId}")
    public R<AiChatSessionDetailVO> sessionDetail(@PathVariable String sessionId, Authentication authentication,
                                                HttpServletRequest request) {
        return R.ok(sessions.detail(sessionId, authentication, request.getRemoteAddr()));
    }
}
