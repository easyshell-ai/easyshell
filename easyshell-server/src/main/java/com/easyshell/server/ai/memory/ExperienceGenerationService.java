package com.easyshell.server.ai.memory;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.AiChatRuns;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static com.easyshell.server.ai.memory.ExperienceGeneration.State.*;

@Service
@RequiredArgsConstructor
public class ExperienceGenerationService {
    private static final int CANDIDATE_PAGE_SIZE = 100;
    private final AgenticConfigService config;
    private final AiChatSessionRepository sessions;
    private final SessionMutationLease leases;
    private final AiChatRuns runs;
    private final SessionSummarizer summaries;
    private final AiBackgroundTasks tasks;
    private final ChatNotificationService notifications;
    private final ConcurrentHashMap<Long, ExperienceGeneration> active = new ConcurrentHashMap<>();

    public ExperienceGeneration latest(Long userId) {
        var progress = active.get(userId);
        return progress == null ? notifications.latestExperienceGeneration(userId) : progress;
    }

    public ExperienceGeneration start(Long userId) {
        var existing = currentGeneration(userId);
        if (existing != null) return existing;
        if (!config.getBoolean("ai.memory.enabled", true)) {
            throw new BusinessException(409, "MEMORY_DISABLED", "MEMORY_DISABLED");
        }
        int minimum = Math.max(1, config.getInt("ai.memory.min-messages-for-summary", 3));
        boolean hasCandidate = !sessions.findExperienceCandidatesAfter(userId, minimum, "", PageRequest.of(0, 1)).isEmpty()
                || !summaries.changedAfter(userId, "", 1).isEmpty();
        return admit(userId, minimum, hasCandidate);
    }

    private synchronized ExperienceGeneration currentGeneration(Long userId) {
        var current = active.get(userId);
        return current != null && (current.active() || !retryCompletion(userId)) ? current : null;
    }

    private synchronized ExperienceGeneration admit(Long userId, int minimum, boolean hasCandidate) {
        var existing = currentGeneration(userId);
        if (existing != null) return existing;
        if (!hasCandidate) return new ExperienceGeneration(null, NO_ELIGIBLE, 0, 0, 0, 0);
        String id = UUID.randomUUID().toString();
        var queued = new ExperienceGeneration(id, QUEUED, 0, 0, 0, 0);
        if (!notifications.experienceGeneration(userId, queued)) {
            throw new BusinessException(503, "Could not start summary generation");
        }
        active.put(userId, queued);
        if (!tasks.submit("experience-generation", id, () -> run(userId, id, minimum))) {
            var failed = new ExperienceGeneration(id, FAILED, 0, 0, 0, 0);
            finish(userId, failed);
            return failed;
        }
        var latest = latest(userId);
        return latest == null ? queued : latest;
    }

    private boolean idleConversation(String sessionId) {
        if (leases.isHeld(sessionId)) return false;
        var run = runs.latest(sessionId);
        return run == null || (run.finalized() && "COMPLETED".equals(run.status()));
    }

    private List<String> idleCandidates(Long userId, int minimum) {
        var candidates = new LinkedHashSet<String>();
        var limit = PageRequest.of(0, CANDIDATE_PAGE_SIZE);
        collect(candidates, after -> sessions.findExperienceCandidatesAfter(userId, minimum, after, limit));
        collect(candidates, after -> summaries.changedAfter(userId, after, CANDIDATE_PAGE_SIZE));
        return List.copyOf(candidates);
    }

    private void collect(Set<String> candidates, Function<String, List<String>> pageAfter) {
        String after = "";
        while (!Thread.currentThread().isInterrupted()) {
            var page = pageAfter.apply(after);
            for (String sessionId : page) {
                if (Thread.currentThread().isInterrupted()) break;
                if (idleConversation(sessionId)) candidates.add(sessionId);
            }
            if (page.size() < CANDIDATE_PAGE_SIZE) break;
            after = page.get(page.size() - 1);
        }
    }

    private void run(Long userId, String id, int minimum) {
        int total = 0;
        int saved = 0, skipped = 0, failed = 0;
        try {
            var candidates = idleCandidates(userId, minimum);
            total = candidates.size();
            if (Thread.currentThread().isInterrupted() || candidates.isEmpty()) {
                finish(userId, new ExperienceGeneration(id,
                        Thread.currentThread().isInterrupted() ? INTERRUPTED : NO_ELIGIBLE, total, 0, 0, 0));
                return;
            }
            update(userId, new ExperienceGeneration(id, RUNNING, total, saved, skipped, failed));
            for (String candidate : candidates) {
                if (Thread.currentThread().isInterrupted()) break;
                var result = !idleConversation(candidate) ? SessionSummarizer.Outcome.SKIPPED
                        : summaries.summarizeInBackground(candidate, userId);
                switch (result) {
                    case SAVED -> saved++;
                    case SKIPPED -> skipped++;
                    case FAILED -> failed++;
                }
                update(userId, new ExperienceGeneration(id, RUNNING, total, saved, skipped, failed));
            }
            var state = saved + skipped + failed < total ? INTERRUPTED : saved == 0 && failed > 0 ? FAILED : COMPLETED;
            finish(userId, new ExperienceGeneration(id, state, total, saved, skipped, failed));
        } catch (RuntimeException error) {
            finish(userId, new ExperienceGeneration(id, FAILED, total, saved, skipped, failed));
            AiBackgroundTasks.logFailure("experience-generation", id, error);
        }
    }

    private void update(Long userId, ExperienceGeneration progress) {
        active.put(userId, progress);
        notifications.experienceGeneration(userId, progress);
    }

    private synchronized void finish(Long userId, ExperienceGeneration progress) {
        active.put(userId, progress);
        retryCompletion(userId);
    }

    private synchronized boolean retryCompletion(Long userId) {
        var progress = active.get(userId);
        if (progress == null) return true;
        if (progress.active() || !notifications.experienceGeneration(userId, progress)) return false;
        active.remove(userId, progress);
        return true;
    }

    @Scheduled(fixedDelay = 10_000)
    void retryUnwrittenCompletions() {
        active.forEach((userId, progress) -> {
            if (!progress.active()) retryCompletion(userId);
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    void interruptPreviousProcessJobs() {
        notifications.interruptExperienceGeneration();
    }
}
