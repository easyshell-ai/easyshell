package com.easyshell.server.ai.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Independent startup recovery for durable steers. It deliberately depends on
 * {@link ChatSteerService} and the queue repository, never on {@link AiChatQueueService},
 * so it cannot create a queue→submission→chat→runs→queue cycle.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChatDeliveryRecovery {
    private final AiChatQueueRepository queue;
    private final ChatSteerService steers;

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        for (String sessionId : queue.sessionsWithSteerWork()) {
            try {
                steers.recoverSession(sessionId);
            } catch (RuntimeException failure) {
                log.warn("Chat steer startup recovery failed: session={} exceptionClass={}",
                        sessionId, failure.getClass().getSimpleName());
            }
        }
    }
}
