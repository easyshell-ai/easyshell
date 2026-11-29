package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ChatRunStatsService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/ai/chat")
@PreAuthorize("hasRole('USER')")
public class AiChatStatsController {
    private final ChatRunStatsService stats;
    private final LiteUserAccess users;

    public AiChatStatsController(ChatRunStatsService stats, LiteUserAccess users) {
        this.stats = stats;
        this.users = users;
    }

    @GetMapping("/sessions/{sessionId}/turn-stats")
    public R<ChatRunStatsService.StatsView> latest(@PathVariable String sessionId, Authentication auth) {
        return R.ok(stats.latest(sessionId, users.requireActive(auth).getId()));
    }
}
