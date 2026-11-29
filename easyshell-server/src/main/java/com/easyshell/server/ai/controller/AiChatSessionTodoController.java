package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.ChatSessionTodoService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat/sessions/{sessionId}/todos")
@PreAuthorize("hasRole('USER')")
public class AiChatSessionTodoController {
    private final ChatSessionTodoService todos;
    private final LiteUserAccess users;

    public AiChatSessionTodoController(ChatSessionTodoService todos, LiteUserAccess users) {
        this.todos = todos;
        this.users = users;
    }

    @GetMapping
    public R<List<ChatSessionTodoService.TodoView>> list(@PathVariable String sessionId, Authentication auth) {
        return R.ok(todos.list(sessionId, users.requireActive(auth).getId()));
    }
}
