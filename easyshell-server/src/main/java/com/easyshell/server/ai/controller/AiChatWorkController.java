package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.service.ChatWorkStateService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1/ai/chat")
public class AiChatWorkController {
    private final ChatWorkStateService work;
    private final AiSessionAccess sessions;
    private final LiteUserAccess users;
    private final AuditLogService audit;

    public AiChatWorkController(ChatWorkStateService work, AiSessionAccess sessions,
            LiteUserAccess users, AuditLogService audit) {
        this.work = work;
        this.sessions = sessions;
        this.users = users;
        this.audit = audit;
    }

    public record WorkAction(String action) {}

    @GetMapping("/work")
    @PreAuthorize("hasRole('USER')")
    public R<List<ChatWorkStateService.WorkView>> list(Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        return R.ok(work.list(userId));
    }

    @PostMapping("/sessions/{sessionId}/work")
    @PreAuthorize("hasRole('USER')")
    public R<Void> act(@PathVariable String sessionId, @RequestBody WorkAction body,
            Authentication authentication, HttpServletRequest http) {
        var user = users.requireActive(authentication);
        AiChatSession session = sessions.requireReadable(sessionId, user.getId());
        String action = body == null || body.action() == null ? "" : body.action().trim().toUpperCase(Locale.ROOT);
        if (!List.of("VIEW", "DONE", "REOPEN").contains(action)) throw new BusinessException(400, "WORK_ACTION_INVALID");
        if (!"VIEW".equals(action) && session.getParentSessionId() != null)
            throw new BusinessException(409, "Child session is read-only");
        switch (action) {
            case "VIEW" -> work.view(sessionId, user.getId());
            case "DONE" -> work.done(sessionId, user.getId());
            case "REOPEN" -> work.reopen(sessionId, user.getId());
            default -> { }
        }
        audit.logSync(user.getId(), user.getUsername(), "AI_CHAT_WORK_" + action, "ai_chat_session",
                sessionId, null, http.getRemoteAddr(), "success");
        return R.ok();
    }
}
