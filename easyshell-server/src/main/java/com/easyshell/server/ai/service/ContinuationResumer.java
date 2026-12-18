package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Claims READY continuations and commits the successor before execution. Only a claim that did
 * not commit a successor can return to READY.
 */
@Slf4j
@Service
public class ContinuationResumer {
    private static final int RETRY_BATCH = 50;
    private volatile AiChatContinuationService.ReadyKey retryCursor;
    private final AiChatContinuationService continuations;
    private final AiChatService chatService;
    private volatile boolean applicationReady;
    private volatile boolean startupRecovered;

    @Autowired
    public ContinuationResumer(AiChatContinuationService continuations, @Lazy AiChatService chatService) {
        this.continuations = continuations;
        this.chatService = chatService;
    }

    /** Crash recovery first, then retry any answer whose run admission previously failed. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        applicationReady = true;
        try {
            retryReady();
        } catch (RuntimeException failure) {
            log.error("Initial continuation retry failed", failure);
        }
    }

    private synchronized boolean recoverStartup() {
        if (startupRecovered) return true;
        try {
            int interrupted = continuations.interruptResuming();
            if (interrupted > 0) log.warn("Marked {} interrupted continuation(s) as INTERRUPTED", interrupted);
            startupRecovered = true;
            return true;
        } catch (RuntimeException failure) {
            log.error("Continuation startup recovery failed", failure);
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${ai.chat.continuation-retry-ms:5000}")
    public void retryReady() {
        if (!applicationReady || !startupRecovered && !recoverStartup()) return;
        continuations.expireDue();
        // A busy session may return to READY on every attempt. Give later rows a turn too.
        var page = continuations.readyAfter(retryCursor, RETRY_BATCH);
        retryCursor = page.size() < RETRY_BATCH ? null : page.get(page.size() - 1);
        for (var candidate : page) {
            String id = candidate.id();
            try {
                tryResume(id);
            } catch (RuntimeException failure) {
                log.warn("Continuation retry failed id={} exception={}", id, failure.getClass().getSimpleName());
            }
        }
    }

    /** Approval may call this afterCommit while the completed transaction is still bound. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public String tryResume(String id) {
        if (id == null || !startupRecovered) return null;
        AiChatContinuationService.Row claimed;
        try {
            claimed = continuations.claimReady(id);
        } catch (RuntimeException failure) {
            log.warn("Continuation claim failed id={} exception={}", id, failure.getClass().getSimpleName());
            return null;
        }
        if (claimed == null) return null;
        try {
            return chatService.resumeChatRun(claimed);
        } catch (RuntimeException failure) {
            // A late exception can only requeue if the same claim still has no successor.
            try {
                if (continuations.revertToReady(claimed)) {
                    if (failure instanceof BusinessException rejected) {
                        log.info("Continuation admission deferred id={} code={}", id, rejected.getCode());
                    } else {
                        log.warn("Continuation admission deferred id={} exception={}", id, failure.getClass().getSimpleName());
                    }
                    return null;
                }
            } catch (RuntimeException reconciliationFailure) {
                log.warn("Continuation claim recovery failed id={} exception={}", id,
                        reconciliationFailure.getClass().getSimpleName());
            }
            log.warn("Continuation admission could not be confirmed id={} exception={}", id, failure.getClass().getSimpleName());
            return null;
        }
    }
}
