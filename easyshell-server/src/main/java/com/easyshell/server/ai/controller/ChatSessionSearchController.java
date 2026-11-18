package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ChatSessionSearchService;
import com.easyshell.server.common.result.R;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat/session-search")
@PreAuthorize("hasRole('USER')")
public class ChatSessionSearchController {
    private final ChatSessionSearchService search;

    public ChatSessionSearchController(ChatSessionSearchService search) {
        this.search = search;
    }

    @GetMapping
    public R<List<ChatSessionSearchService.Result>> search(@RequestParam("q") String query,
            Authentication auth) {
        return R.ok(search.search(query, (Long) auth.getPrincipal()));
    }
}
