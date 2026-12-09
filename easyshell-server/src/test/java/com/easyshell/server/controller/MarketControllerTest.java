package com.easyshell.server.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MarketControllerTest {
    @Test
    void forwardsAnOptionalOperatingSystemWithoutChangingLegacyRequests() throws Exception {
        var query = new AtomicReference<String>();
        var official = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        official.createContext("/api/v1/scripts", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] body = """
                    {"data":[{"slug":"disk-space","supportedOS":["ubuntu"]}],"appliedOS":"ubuntu"}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) {
                stream.write(body);
            }
        });
        official.start();
        try {
            var controller = new MarketController("http://127.0.0.1:" + official.getAddress().getPort(),
                    new ObjectMapper());
            var filtered = controller.scripts(2, 5, "磁盘 +", "monitoring", "Ubuntu", "stars");
            assertThat(filtered.getCode()).isEqualTo(200);
            assertThat(query.get()).contains("page=2", "limit=5", "category=monitoring", "sort=stars",
                    "q=%E7%A3%81%E7%9B%98%20%2B", "os=ubuntu");
            assertThat(filtered.getData().path("appliedOS").asText()).isEqualTo("ubuntu");

            assertThat(controller.scripts(1, 24, null, null, null, "downloads").getCode()).isEqualTo(200);
            assertThat(query.get()).isEqualTo("page=1&limit=24&sort=downloads");
        } finally {
            official.stop(0);
        }
    }
}
