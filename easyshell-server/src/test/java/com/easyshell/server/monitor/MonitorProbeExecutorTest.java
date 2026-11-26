package com.easyshell.server.monitor;

import com.easyshell.server.monitor.model.MonitorProbe;
import com.easyshell.server.monitor.service.MonitorProbeExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class MonitorProbeExecutorTest {
    private final MonitorProbeExecutor executor = new MonitorProbeExecutor(new ObjectMapper());

    @Test
    void tcpProbeCountsASuccessfulConnect() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            MonitorProbe probe = probe("TCP", "127.0.0.1",
                    "{\"port\":" + server.getLocalPort() + ",\"attempts\":2}");
            var outcome = executor.execute(probe);
            assertThat(outcome.status()).isEqualTo("HEALTHY");
            assertThat(outcome.metrics().get("success_percent").value()).isEqualTo(100.0);
        }
    }

    @Test
    void httpProbeRecordsStatusAndResponseTime() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            MonitorProbe probe = probe("HTTP", "http://127.0.0.1:" + server.getAddress().getPort() + "/health",
                    "{\"expectedStatus\":200}");
            var outcome = executor.execute(probe);
            assertThat(outcome.status()).isEqualTo("HEALTHY");
            assertThat(outcome.metrics().get("status_code").value()).isEqualTo(200.0);
            assertThat(outcome.metrics()).containsKey("response_ms");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void bandwidthProbeMeasuresDownloadedBytes() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/file", exchange -> {
            byte[] body = new byte[128 * 1024];
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            MonitorProbe probe = probe("BANDWIDTH", "http://127.0.0.1:" + server.getAddress().getPort() + "/file",
                    "{\"maxBytes\":131072}");
            var outcome = executor.execute(probe);
            assertThat(outcome.status()).isEqualTo("HEALTHY");
            assertThat(outcome.metrics().get("mbps").value()).isGreaterThan(0);
            assertThat(outcome.metrics().get("bytes").value()).isEqualTo(131072.0);
        } finally {
            server.stop(0);
        }
    }

    private static MonitorProbe probe(String kind, String target, String config) {
        MonitorProbe probe = new MonitorProbe();
        probe.setKind(kind);
        probe.setTarget(target);
        probe.setConfigJson(config);
        probe.setTimeoutSeconds(5);
        return probe;
    }
}
