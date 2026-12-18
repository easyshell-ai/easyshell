package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.service.AiChatQuestionService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/ai/chat/questions")
public class AiChatQuestionController {
    private final AiChatQuestionService questions;
    private final LiteUserAccess users;

    public AiChatQuestionController(AiChatQuestionService questions, LiteUserAccess users) {
        this.questions = questions;
        this.users = users;
    }

    @GetMapping
    @PreAuthorize("hasRole('USER')")
    public R<List<AiChatQuestionService.QuestionView>> list(@RequestParam String sessionId,
            @RequestParam(defaultValue = "true") boolean includeDescendants, Authentication authentication) {
        Long userId = users.requireActive(authentication).getId();
        return R.ok(questions.list(sessionId, userId, includeDescendants));
    }

    /** For the preceding page, pass the oldest returned question's createdAt and id unchanged. */
    @GetMapping("/history")
    @PreAuthorize("hasRole('USER')")
    public R<List<AiChatQuestionService.QuestionView>> history(@RequestParam String sessionId,
            @RequestParam(defaultValue = "true") boolean includeDescendants,
            @RequestParam(required = false) String beforeCreatedAt, @RequestParam(required = false) String beforeId,
            Authentication auth) {
        return R.ok(questions.history(sessionId, (Long) auth.getPrincipal(), includeDescendants, beforeCreatedAt, beforeId));
    }

    @PreAuthorize("hasRole('USER')")
    public R<List<AiChatQuestionService.QuestionView>> history(String sessionId, boolean includeDescendants,
                                                              Authentication auth) {
        return history(sessionId, includeDescendants, null, null, auth);
    }

    @PostMapping("/{questionId}/answer")
    @PreAuthorize("hasRole('USER')")
    public R<AiChatQuestionService.AnswerResult> answer(@PathVariable String questionId,
            @RequestBody AiChatQuestionService.AnswerRequest request, Authentication authentication,
            HttpServletRequest http) {
        Long userId = users.requireActive(authentication).getId();
        return R.ok(questions.answer(questionId, request, userId, http.getRemoteAddr()));
    }
}
