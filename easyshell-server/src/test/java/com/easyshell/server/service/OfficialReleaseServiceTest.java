package com.easyshell.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OfficialReleaseServiceTest {
    private static final String GITHUB_RELEASE = """
            {"tag_name":"v2.0.10","draft":false,"prerelease":false,"assets":[
              {"name":"easyshell-deploy.tar.gz","state":"uploaded"},
              {"name":"install.sh","state":"uploaded"},
              {"name":"SHA256SUMS","state":"uploaded"}
            ]}
            """;

    @Test
    void readsAndCachesTheOfficialVersion() throws Exception {
        assertLookup(200, """
                {"data":{"version":"2.0.10"}}
                """, GITHUB_RELEASE, "2.0.10", 0);
    }

    @Test
    void fallsBackWhenTheWebsiteEndpointIsMissingOrUnavailable() throws Exception {
        assertLookup(404, "not deployed", GITHUB_RELEASE, "2.0.10", 1);
        assertLookup(503, "{}", GITHUB_RELEASE, "2.0.10", 1);
        assertLookup(200, "not JSON", GITHUB_RELEASE, "2.0.10", 1);
    }

    @Test
    void ignoresPrereleasesDraftsMissingAssetsAndUnavailableData() throws Exception {
        assertLookup(200, """
                {"data":{"version":"2.0.10-rc.1"}}
                """, GITHUB_RELEASE.replace("\"prerelease\":false", "\"prerelease\":true"), null, 1);
        assertLookup(404, "", GITHUB_RELEASE.replace("\"draft\":false", "\"draft\":true"), null, 1);
        assertLookup(404, "", GITHUB_RELEASE.replace("SHA256SUMS", "other"), null, 1);
        assertLookup(404, "", "not JSON", null, 1);
    }

    private void assertLookup(int status, String body, String fallback, String expected, int fallbackCalls) throws Exception {
        var requests = new AtomicInteger();
        var githubRequests = new AtomicInteger();
        var official = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        official.createContext("/api/v1/releases/latest", exchange -> respond(exchange, status, body, requests));
        official.createContext("/repos/easyshell-ai/easyshell/releases/latest",
                exchange -> respond(exchange, 200, fallback, githubRequests));
        official.start();
        try {
            String baseUrl = "http://127.0.0.1:" + official.getAddress().getPort();
            var service = new OfficialReleaseService(baseUrl, baseUrl, new ObjectMapper());
            assertThat(service.latestVersion().orElse(null)).isEqualTo(expected);
            assertThat(service.latestVersion().orElse(null)).isEqualTo(expected);
            assertThat(requests.get()).isEqualTo(1);
            assertThat(githubRequests.get()).isEqualTo(fallbackCalls);
        } finally {
            official.stop(0);
        }
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body, AtomicInteger requests)
            throws java.io.IOException {
        requests.incrementAndGet();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }
}
