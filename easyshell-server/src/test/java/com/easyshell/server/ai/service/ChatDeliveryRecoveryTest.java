package com.easyshell.server.ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChatDeliveryRecovery")
class ChatDeliveryRecoveryTest {
    @Mock private AiChatQueueRepository queue;
    @Mock private ChatSteerService steers;

    @Test
    void startupRecoversEverySessionWithSteerWork() {
        when(queue.sessionsWithSteerWork()).thenReturn(List.of("s1", "s2"));
        var recovery = new ChatDeliveryRecovery(queue, steers);

        recovery.recover();

        verify(steers).recoverSession("s1");
        verify(steers).recoverSession("s2");
    }

    @Test
    void oneBrokenSessionDoesNotStopTheOthers() {
        when(queue.sessionsWithSteerWork()).thenReturn(List.of("s1", "s2"));
        doThrow(new IllegalStateException("db")).when(steers).recoverSession("s1");
        var recovery = new ChatDeliveryRecovery(queue, steers);

        recovery.recover();

        verify(steers).recoverSession("s1");
        verify(steers).recoverSession("s2");
    }
}
