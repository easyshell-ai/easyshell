package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebFetchToolTest {

    private HttpServer server;
    private int port;
    private final AtomicInteger protectedRequests = new AtomicInteger();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        server.createContext("/ok", exchange -> {
            byte[] body = ("<html><head><title>Hello</title></head><body><p>Body text</p>"
                    + "<script>evil()</script></body></html>").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            protectedRequests.incrementAndGet();
            exchange.getResponseHeaders().add("Location",
                    "http://127.0.0.1:" + protectedPort() + "/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/large", exchange -> {
            byte[] body = new byte[10_000];
            java.util.Arrays.fill(body, (byte) 'a');
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/slow", exchange -> {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "late".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** The protected server a redirect must never reach. */
    private HttpServer protectedServer;
    private int protectedPort;

    private int protectedPort() {
        if (protectedServer == null) {
            try {
                protectedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                protectedPort = protectedServer.getAddress().getPort();
                protectedServer.createContext("/secret", exchange -> {
                    protectedRequests.incrementAndGet();
                    exchange.sendResponseHeaders(200, 2);
                    exchange.getResponseBody().write("no".getBytes(StandardCharsets.UTF_8));
                    exchange.close();
                });
                protectedServer.start();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
        return protectedPort;
    }

    private AgenticConfigService config(int timeoutMs, int maxBody, int maxChars) {
        AgenticConfigService config = mock(AgenticConfigService.class);
        when(config.getBoolean(eq("ai.web.enabled"), eq(true))).thenReturn(true);
        when(config.getInt(eq("ai.web.fetch-timeout-ms"), anyInt())).thenReturn(timeoutMs);
        when(config.getInt(eq("ai.web.max-body-size-bytes"), anyInt())).thenReturn(maxBody);
        when(config.getInt(eq("ai.web.max-redirects"), anyInt())).thenReturn(3);
        when(config.getInt(eq("ai.web.max-content-chars"), anyInt())).thenReturn(maxChars);
        when(config.getInt(eq("ai.web.max-concurrency"), anyInt())).thenReturn(4);
        return config;
    }

    private OutboundAddressPolicy allowLoopbackOnly() {
        return new OutboundAddressPolicy() {
            @Override
            public boolean isAllowed(InetAddress address) {
                return address.isLoopbackAddress() || super.isAllowed(address);
            }
        };
    }

    @Test
    void normalPageIsFetchedAndScriptsAreRemoved() {
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000),
                host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")},
                allowLoopbackOnly());

        String source = "http://public.test:" + port + "/ok";
        WebFetchResult outcome = tool.fetch(source);

        assertTrue(outcome.succeeded(), outcome.text());
        assertEquals("Body text", outcome.body());
        assertEquals(source, outcome.sourceUrl());
        assertFalse(outcome.truncated());
        assertEquals("【网页标题】Hello\n【来源 URL】" + source + "\n【正文内容】\nBody text", outcome.text());
        assertFalse(outcome.text().contains("evil"), outcome.text());
    }

    @Test
    void anyBlockedAddressInTheResolvedSetRejectsBeforeConnecting() throws Exception {
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000),
                host -> new InetAddress[] {
                        InetAddress.getByName("8.8.8.8"),
                        InetAddress.getByName("127.0.0.1")
                });

        WebFetchResult outcome = tool.fetch("http://mixed.test:" + port + "/ok");

        assertFalse(outcome.succeeded());
        assertEquals(WebFetchResult.Code.WEB_FETCH_BLOCKED, outcome.error().code());
        assertTrue(outcome.text().contains("内网地址"), outcome.text());
        assertEquals(0, protectedRequests.get());
    }

    @Test
    void ipv6UniqueLocalAddressIsRejected() throws Exception {
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000),
                host -> new InetAddress[] {InetAddress.getByName("fd00::1")});

        WebFetchResult outcome = tool.fetch("http://v6.internal.test/");

        assertFalse(outcome.succeeded());
        assertEquals(0, protectedRequests.get());
    }

    @Test
    void resolutionIsPinnedToTheFirstAnswerForTheWholeFetch() {
        AtomicInteger resolutions = new AtomicInteger();
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000), host -> {
            if (resolutions.incrementAndGet() == 1) {
                return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            }
            // A rebinding answer must never be used: the first answer is pinned.
            throw new IllegalStateException("second resolution must not happen");
        }, allowLoopbackOnly());

        WebFetchResult outcome = tool.fetch("http://rebind.test:" + port + "/ok");

        assertTrue(outcome.succeeded(), outcome.text());
        assertEquals(1, resolutions.get());
        assertEquals(0, protectedRequests.get());
    }

    @Test
    void rebindingToLoopbackAfterAPublicAnswerIsStillBlockedFromTheStart() {
        AtomicInteger resolutions = new AtomicInteger();
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000), host -> {
            if (resolutions.incrementAndGet() == 1) {
                return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            }
            return new InetAddress[] {InetAddress.getByName("8.8.8.8")};
        });

        WebFetchResult outcome = tool.fetch("http://rebind-private.test:" + port + "/ok");

        assertFalse(outcome.succeeded());
        assertEquals(1, resolutions.get());
        assertEquals(0, protectedRequests.get());
    }

    @Test
    void redirectToLoopbackIsRejectedBeforeTheProtectedServiceIsContacted() {
        // Bind the public-looking page to 127.0.0.2 so the policy can allow that address and
        // still block 127.0.0.1, which is where the redirect points.
        HttpServer publicServer;
        try {
            publicServer = HttpServer.create(new InetSocketAddress("127.0.0.2", 0), 0);
        } catch (BindException e) {
            Assumptions.assumeTrue(false, "127.0.0.2 is not available on this host");
            return;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        try {
            int redirectPort = publicServer.getAddress().getPort();
            publicServer.createContext("/redirect", exchange -> {
                exchange.getResponseHeaders().add("Location",
                        "http://127.0.0.1:" + protectedPort() + "/secret");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            publicServer.start();

            OutboundAddressPolicy policy = new OutboundAddressPolicy() {
                @Override
                public boolean isAllowed(InetAddress address) {
                    String host = address.getHostAddress();
                    if ("127.0.0.2".equals(host)) {
                        return true;
                    }
                    if ("127.0.0.1".equals(host)) {
                        return false;
                    }
                    return super.isAllowed(address);
                }
            };
            WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000),
                    host -> new InetAddress[] {InetAddress.getByName(
                            "public.test".equals(host) ? "127.0.0.2" : host)}, policy);

            WebFetchResult outcome = tool.fetch("http://public.test:" + redirectPort + "/redirect");

            assertFalse(outcome.succeeded());
            assertEquals(WebFetchResult.Code.WEB_FETCH_BLOCKED, outcome.error().code());
            assertTrue(outcome.text().contains("内网地址"), outcome.text());
            assertEquals(0, protectedRequests.get());
        } finally {
            publicServer.stop(0);
        }
    }

    @Test
    void oversizedBodyIsTruncated() {
        WebFetchTool tool = new WebFetchTool(config(5_000, 100, 10_000),
                host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")},
                allowLoopbackOnly());

        WebFetchResult outcome = tool.fetch("http://public.test:" + port + "/large");

        assertTrue(outcome.succeeded(), outcome.text());
        assertEquals("a".repeat(100), outcome.body());
        assertTrue(outcome.truncated());
        assertTrue(outcome.text().length() < 500, "body must be bounded, was " + outcome.text().length());
    }

    @Test
    void slowResponseEndsAtTheConfiguredTimeout() {
        WebFetchTool tool = new WebFetchTool(config(200, 1_048_576, 8_000),
                host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")},
                allowLoopbackOnly());

        long started = System.nanoTime();
        WebFetchResult outcome = tool.fetch("http://public.test:" + port + "/slow");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertFalse(outcome.succeeded());
        assertTrue(elapsedMs < 2_000, "fetch took " + elapsedMs + "ms");
    }

    @Test
    void userInfoAndNonHttpSchemesAreRejected() {
        WebFetchTool tool = new WebFetchTool(config(5_000, 1_048_576, 8_000),
                host -> new InetAddress[] {InetAddress.getByName("127.0.0.1")},
                allowLoopbackOnly());

        assertFalse(tool.fetch("http://user:pass@public.test/").succeeded());
        assertFalse(tool.fetch("ftp://public.test/file").succeeded());
        assertFalse(tool.fetch("file:///etc/passwd").succeeded());
    }

    @AfterEach
    void stopProtectedServer() {
        if (protectedServer != null) {
            protectedServer.stop(0);
        }
    }
}
