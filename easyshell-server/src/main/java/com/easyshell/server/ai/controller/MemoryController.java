package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.memory.ExperienceGeneration;
import com.easyshell.server.ai.memory.ExperienceGenerationService;
import com.easyshell.server.ai.memory.PinnedExperienceService;
import com.easyshell.server.ai.memory.SessionSummarizer;
import com.easyshell.server.ai.model.entity.AiSessionSummary;
import com.easyshell.server.ai.repository.AiSessionSummaryRepository;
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
    private final AiChatService aiChatService;
    @org.springframework.beans.factory.annotation.Autowired
    private com.easyshell.server.security.LiteUserAccess users;
    @org.springframework.beans.factory.annotation.Autowired
    private SessionSummarizer summarizer;
    @org.springframework.beans.factory.annotation.Autowired
    private ExperienceGenerationService generation;
    @org.springframework.beans.factory.annotation.Autowired
    private PinnedExperienceService pinnedExperience;

    private static final int MAX_PAGE_SIZE = 100;

    @GetMapping
    public R<Page<AiSessionSummary>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size, Authentication auth) {
        Long userId = principalId(auth);
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        // Let the database paginate: loading every summary just to slice it makes the settings page slow.
        return R.ok(sessionSummaryRepository.findByUserId(userId, pageable));
    }

    @GetMapping("/{id}")
    public R<AiSessionSummary> getById(@PathVariable Long id, Authentication auth) {
        Long userId = principalId(auth);
        return sessionSummaryRepository.findByIdAndUserId(id, userId)
                .map(R::ok)
                .orElse(R.fail("Memory not found"));
    }

    @DeleteMapping("/{id}")
    @Transactional
    public R<Void> delete(@PathVariable Long id, Authentication auth) {
        Long userId = principalId(auth);
        return sessionSummaryRepository.findByIdAndUserId(id, userId).map(summary -> {
            sessionSummaryRepository.deleteById(id);
            // Keep summaryGenerated set: deletion means forget, not automatic regeneration.
            return R.<Void>ok(null);
        }).orElse(R.fail("Memory not found"));
    }

    @DeleteMapping
    @Transactional
    public R<Void> clearAll(Authentication auth) {
        Long userId = principalId(auth);
        sessionSummaryRepository.deleteAll(sessionSummaryRepository.findByUserId(userId));
        // Do not reset summaryGenerated: an explicit forget must not silently recreate data.
        return R.ok(null);
    }

    @PostMapping("/trigger-summarization")
    public R<String> triggerSummarization(Authentication auth) {
        Long userId = principalId(auth);
        int count = aiChatService.triggerAllSessionSummarization(userId);
        return R.ok("Triggered summarization for " + count + " sessions");
    }

    @GetMapping("/generation")
    public R<ExperienceGeneration> getGeneration(Authentication auth) {
        return R.ok(generation.latest(principalId(auth)));
    }

    @PostMapping("/generation")
    public R<ExperienceGeneration> startGeneration(Authentication auth) {
        return R.ok(generation.start(principalId(auth)));
    }

    public record PinRequest(Boolean pinned) {}

    @PutMapping("/{id}/pin")
    public R<AiSessionSummary> setPin(@PathVariable Long id, @RequestBody PinRequest request, Authentication auth) {
        Long userId = principalId(auth);
        if (request.pinned() == null) throw new BusinessException(400, "Pin state is required");
        return R.ok(pinnedExperience.setPinned(userId, id, request.pinned()));
    }

    @PostMapping("/rebuild-index")
    public R<Void> rebuildIndex(Authentication auth) {
        if (!summarizer.rebuildIndex(principalId(auth))) {
            throw new BusinessException(429, "MEMORY_INDEX_BUSY");
        }
        return R.ok();
    }

    private Long principalId(Authentication auth) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Long userId) || userId <= 0) {
            throw new BusinessException(401, "Authentication required");
        }
        // Disabled or missing accounts are an authorization failure (403), not a login failure.
        users.requireActive(userId);
        return userId;
    }

}
