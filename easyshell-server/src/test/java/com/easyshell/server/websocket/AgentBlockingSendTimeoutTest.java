package com.easyshell.server.websocket;

import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;

class AgentBlockingSendTimeoutTest {
    @Test void realTomcatBlockingWriteTimesOutWhenPeerStopsReading() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var releasePeer = new CountDownLatch(1);
        try (var listener = new ServerSocket()) {
            listener.setReceiveBufferSize(1024);
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            var peer = executor.submit(() -> {
                try (var socket = listener.accept()) {
                    socket.setReceiveBufferSize(1024);
                    var input = socket.getInputStream();
                    var request = new StringBuilder();
                    int next;
                    while ((next = input.read()) != -1) {
                        request.append((char) next);
                        if (request.toString().endsWith("\r\n\r\n")) break;
                    }
                    String key = Arrays.stream(request.toString().split("\r\n"))
                            .filter(line -> line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:"))
                            .findFirst().orElseThrow().split(":", 2)[1].trim();
                    String accept = Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
                    socket.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    // Deliberately never drain a WebSocket byte after the handshake.
                    if (!releasePeer.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("peer release missing");
                }
                return null;
            });
            var container = new org.apache.tomcat.websocket.WsWebSocketContainer();
            try {
                var nativeSession = container.connectToServer(new jakarta.websocket.Endpoint() {
                    @Override public void onOpen(jakarta.websocket.Session session, jakarta.websocket.EndpointConfig config) { }
                }, jakarta.websocket.ClientEndpointConfig.Builder.create().build(),
                        URI.create("ws://127.0.0.1:" + listener.getLocalPort() + "/blocked"));
                var spring = new StandardWebSocketSession(null, new HashMap<>(), null, null);
                spring.initializeNativeSession(nativeSession);
                AgentWebSocketHandler.configureBlockingSendTimeout(spring);
                assertThat(nativeSession.getUserProperties()).containsEntry(
                        AgentWebSocketHandler.BLOCKING_SEND_TIMEOUT_PROPERTY, 4000L);
                long started = System.nanoTime();
                assertThatThrownBy(() -> spring.sendMessage(new TextMessage("x".repeat(16 * 1024 * 1024))))
                        .isInstanceOf(java.io.IOException.class);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(elapsed).isBetween(2500L, 12000L);
                System.out.println("Tomcat real blocked write exited after " + elapsed + " ms");
            } finally { releasePeer.countDown(); container.destroy(); }
            peer.get(5, TimeUnit.SECONDS);
        } finally { releasePeer.countDown(); executor.shutdownNow(); }
    }
}
