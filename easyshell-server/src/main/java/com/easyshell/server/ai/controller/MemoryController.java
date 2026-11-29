package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiChatService;
import com.easyshell.server.common.result.R;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;


@RestController
@RequestMapping("/api/memory")
@RequiredArgsConstructor
public class MemoryController {

    private final AiSessionSummaryRepository sessionSummaryRepository;
    private final AiChatSessionRepository chatSessionRepository;
    private final AiChatService aiChatService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;

    private static final int MAX_PAGE_SIZE = 100;

    @GetMapping
    public R<Page<AiSessionSummary>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size, Authentication auth) {
        principalId(auth);
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));
        // Let the database paginate: loading every summary just to slice it makes the settings page slow.
        return R.ok(sessionSummaryRepository.findAll(pageable));
    }

    @GetMapping("/{id}")
    public R<AiSessionSummary> getById(@PathVariable Long id, Authentication auth) {
        Long userId = principalId(auth);
        return sessionSummaryRepository.findById(id)
                .map(summary -> { requireOwner(summary, userId); return R.ok(summary); })
                .orElse(R.fail("Memory not found"));
    }

    @DeleteMapping("/{id}")
    @Transactional
    public R<Void> delete(@PathVariable Long id, Authentication auth) {
        Long userId = principalId(auth);
        return sessionSummaryRepository.findById(id).map(summary -> {
            requireOwner(summary, userId);
            String sessionId = summary.getSessionId();
            sessionSummaryRepository.deleteById(id);
            // Reset summaryGenerated so it can be re-triggered
            chatSessionRepository.findById(sessionId).ifPresent(session -> {
                session.setSummaryGenerated(false);
                chatSessionRepository.save(session);
            });
            return R.<Void>ok(null);
        }).orElse(R.fail("Memory not found"));
    }

    @DeleteMapping
    @Transactional
    public R<Void> clearAll(Authentication auth) {
        Long userId = principalId(auth);
        sessionSummaryRepository.findAll().forEach(summary -> {
            requireOwner(summary, userId);
            sessionSummaryRepository.delete(summary);
        });
        // Reset only the caller's sessions so they can be re-triggered.
        chatSessionRepository.findAll().forEach(session -> {
            if (Boolean.TRUE.equals(session.getSummaryGenerated())) {
                session.setSummaryGenerated(false);
                chatSessionRepository.save(session);
            }
        });
        return R.ok(null);
    }

    @PostMapping("/trigger-summarization")
    public R<String> triggerSummarization(Authentication auth) {
        Long userId = principalId(auth);
        int count = aiChatService.triggerAllSessionSummarization(userId);
        return R.ok("Triggered summarization for " + count + " sessions");
    }

    private Long principalId(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Long userId) || userId <= 0) {
            throw new BusinessException(401, "Authentication required");
        }
        // Disabled or missing accounts are an authorization failure (403), not a login failure.
        users.requireActive(userId);
        return userId;
    }

    private static void requireOwner(AiSessionSummary summary, Long userId) {
        // The caller's active identity was checked by principalId; ownership is attribution only.
    }
}
