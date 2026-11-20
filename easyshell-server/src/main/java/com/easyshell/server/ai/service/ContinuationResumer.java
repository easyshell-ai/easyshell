package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Claims READY continuations and starts one new run. The conditional update in the table is the
 * exactly-once gate; a failed admission returns the record to READY for a later scheduled retry.
 */
@Slf4j
@Service
public class ContinuationResumer {
    private final AiChatContinuationService continuations;
    private final AiChatService chatService;

    @Autowired
    public ContinuationResumer(AiChatContinuationService continuations, @Lazy AiChatService chatService) {
        this.continuations = continuations;
        this.chatService = chatService;
    }

    /** Crash recovery first, then retry any answer whose run admission previously failed. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        if (!continuations.suspendEnabled()) return;
        try {
            int interrupted = continuations.interruptResuming();
            if (interrupted > 0) log.warn("Marked {} interrupted continuation(s) as INTERRUPTED", interrupted);
            continuations.expireDue();
            retryReady();
        } catch (RuntimeException failure) {
            log.error("Continuation startup recovery failed", failure);
        }
    }

    @Scheduled(fixedDelayString = "${ai.chat.continuation-retry-ms:5000}")
    public void retryReady() {
        if (!continuations.suspendEnabled()) return;
        continuations.expireDue();
        for (String id : continuations.readyIds(50)) {
            try {
                tryResume(id);
            } catch (RuntimeException failure) {
                log.warn("Continuation retry failed id={} exception={}", id, failure.getClass().getSimpleName());
            }
        }
    }

    /** Returns the new run id, or null when another claimant won or the record became STALE. */
    public String tryResume(String id) {
        if (id == null || !continuations.suspendEnabled()) return null;
        AiChatContinuationService.Row claimed = continuations.claimReady(id);
        if (claimed == null) return null;
        try {
            String runId = chatService.resumeChatRun(id);
            if (runId == null) return null; // revalidation already marked the record STALE
            continuations.markResumed(id);
            return runId;
        } catch (BusinessException rejected) {
            // Admission failure (capacity or a concurrent session mutation) keeps the answer durable.
            continuations.revertToReady(id);
            log.info("Continuation admission deferred id={} code={}", id, rejected.getCode());
            return null;
        } catch (RuntimeException failure) {
            continuations.revertToReady(id);
            log.warn("Continuation resume deferred id={} exception={}", id, failure.getClass().getSimpleName());
            return null;
        }
    }
}
