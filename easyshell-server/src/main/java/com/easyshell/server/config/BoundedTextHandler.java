package com.easyshell.server.config;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;

/** Keep small container buffers and allocate the rest only for an in-flight split message. */
final class BoundedTextHandler extends WebSocketHandlerDecorator {
    static final int MAX_CHARS = 1024 * 1024;
    private static final String PARTS = BoundedTextHandler.class.getName();

    BoundedTextHandler(WebSocketHandler delegate) {
        super(delegate);
    }

    @Override public boolean supportsPartialMessages() { return true; }

    @Override
    public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) throws Exception {
        if (!(message instanceof TextMessage text)) {
            super.handleMessage(session, message);
            return;
        }
        // Jakarta WebSocket serializes incoming message callbacks per session. Control frames may interleave.
        var attributes = session.getAttributes();
        var parts = (StringBuilder) attributes.get(PARTS);
        int length = text.getPayload().length();
        if (length > MAX_CHARS - (parts == null ? 0 : parts.length())) {
            attributes.remove(PARTS);
            session.close(CloseStatus.TOO_BIG_TO_PROCESS);
            return;
        }
        if (!text.isLast()) {
            if (parts == null) attributes.put(PARTS, new StringBuilder(text.getPayload()));
            else parts.append(text.getPayload());
            return;
        }
        if (parts == null) {
            super.handleMessage(session, text);
        } else {
            attributes.remove(PARTS);
            super.handleMessage(session, new TextMessage(parts.append(text.getPayload()).toString()));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        session.getAttributes().remove(PARTS);
        super.afterConnectionClosed(session, status);
    }
}
