package com.easyshell.server.config;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;

import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class BoundedTextHandlerTest {
    private final WebSocketHandler delegate = mock(WebSocketHandler.class);
    private final BoundedTextHandler handler = new BoundedTextHandler(delegate);

    private WebSocketSession session() {
        var session = mock(WebSocketSession.class);
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        return session;
    }

    @Test void splitMessagesRemainPrivateToTheSocketAndControlFramesPassThrough() throws Exception {
        var a = session();
        var b = session();
        var pong = new PongMessage();
        var direct = new TextMessage("direct");
        handler.handleMessage(a, new TextMessage("first-", false));
        handler.handleMessage(a, pong);
        handler.handleMessage(b, direct);
        handler.handleMessage(a, new TextMessage("last"));
        var order = inOrder(delegate);
        order.verify(delegate).handleMessage(a, pong);
        order.verify(delegate).handleMessage(b, direct);
        order.verify(delegate).handleMessage(eq(a), argThat(m -> m.isLast() && "first-last".equals(m.getPayload())));
        verifyNoMoreInteractions(delegate);
        assertThat(a.getAttributes()).isEmpty();
        assertThat(b.getAttributes()).isEmpty();
    }

    @Test void theLimitAppliesToTheWholeMessageAndAbandonedPartsAreReleased() throws Exception {
        var a = session();
        var b = session();
        var part = new TextMessage("x".repeat(8192), false);
        for (int i = 0; i < BoundedTextHandler.MAX_CHARS / 8192; i++) {
            handler.handleMessage(a, part);
            handler.handleMessage(b, part);
        }
        verifyNoInteractions(delegate);
        handler.handleMessage(a, new TextMessage(""));
        verify(delegate).handleMessage(eq(a), argThat(m -> m.getPayloadLength() == BoundedTextHandler.MAX_CHARS));
        handler.handleMessage(b, new TextMessage("x"));
        verify(b).close(CloseStatus.TOO_BIG_TO_PROCESS);
        verifyNoMoreInteractions(delegate);
        assertThat(b.getAttributes()).isEmpty();
        handler.handleMessage(a, part);
        handler.afterConnectionClosed(a, CloseStatus.NORMAL);
        assertThat(a.getAttributes()).isEmpty();
    }
}
