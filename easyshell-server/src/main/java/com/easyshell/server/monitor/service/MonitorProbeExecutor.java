package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.model.MonitorProbe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Server-side network probes. Shell execution stays on the agent and is not implemented here. */
@Component
public class MonitorProbeExecutor {
    private static final Pattern LOSS = Pattern.compile("(\\d+(?:\\.\\d+)?)%\\s+packet loss", Pattern.CASE_INSENSITIVE);
    private static final Pattern RTT = Pattern.compile("(?:rtt|round-trip)[^=]*=\\s*([\\d.]+)/([\\d.]+)/([\\d.]+)/([\\d.]+)");

    private final ObjectMapper json;

    public MonitorProbeExecutor(ObjectMapper json) {
        this.json = json;
    }

    public record Metric(String key, Double value, String unit) { }

    public record Outcome(String status, String message, String errorCode,
                          Map<String, Metric> metrics) { }

    public Outcome execute(MonitorProbe probe) throws Exception {
        JsonNode config = config(probe.getConfigJson());
        return switch (probe.getKind()) {
            case "PING" -> ping(probe, config);
            case "TCP" -> tcp(probe, config);
            case "HTTP" -> http(probe, config);
            case "BANDWIDTH" -> bandwidth(probe, config);
            default -> new Outcome("FAILED", "Unsupported probe kind", "UNSUPPORTED_KIND", Map.of());
        };
    }

    private Outcome ping(MonitorProbe probe, JsonNode config) throws Exception {
        int count = Math.min(20, Math.max(1, config.path("count").asInt(5)));
        ProcessBuilder command = new ProcessBuilder("ping", "-c", String.valueOf(count),
                "-W", String.valueOf(Math.max(1, probe.getTimeoutSeconds())), probe.getTarget())
                .redirectErrorStream(true);
        command.environment().put("LC_ALL", "C");
        Process process = command.start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        boolean finished = process.waitFor(Math.max(2, probe.getTimeoutSeconds() + 2L), TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return new Outcome("UNKNOWN", "ping timed out", "TIMEOUT", Map.of());
        }
        Map<String, Metric> metrics = new LinkedHashMap<>();
        Matcher loss = LOSS.matcher(output);
        Matcher rtt = RTT.matcher(output);
        double packetLoss = loss.find() ? Double.parseDouble(loss.group(1)) : (process.exitValue() == 0 ? 0 : 100);
        metrics.put("packet_loss_percent", new Metric("packet_loss_percent", packetLoss, "%"));
        if (rtt.find()) {
            metrics.put("rtt_min_ms", new Metric("rtt_min_ms", Double.parseDouble(rtt.group(1)), "ms"));
            metrics.put("rtt_avg_ms", new Metric("rtt_avg_ms", Double.parseDouble(rtt.group(2)), "ms"));
            metrics.put("rtt_max_ms", new Metric("rtt_max_ms", Double.parseDouble(rtt.group(3)), "ms"));
        }
        String status = process.exitValue() == 0 && packetLoss < 100 ? "HEALTHY" : "UNHEALTHY";
        return new Outcome(status, firstLine(output), process.exitValue() == 0 ? null : "PING_FAILED", metrics);
    }

    private Outcome tcp(MonitorProbe probe, JsonNode config) throws Exception {
        int port = config.path("port").asInt(0);
        if (port < 1 || port > 65535) {
            return new Outcome("FAILED", "TCP port is invalid", "INVALID_PORT", Map.of());
        }
        int attempts = Math.min(10, Math.max(1, config.path("attempts").asInt(3)));
        int timeoutMs = Math.max(500, probe.getTimeoutSeconds() * 1000);
        long total = 0;
        int success = 0;
        long max = 0;
        for (int i = 0; i < attempts; i++) {
            long start = System.nanoTime();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(probe.getTarget(), port), timeoutMs);
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                success++;
                total += elapsed;
                max = Math.max(max, elapsed);
            } catch (Exception ignored) {
                // Keep the attempt as a failure; never turn a failed connect into a zero.
            }
        }
        double successPercent = success * 100.0 / attempts;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        metrics.put("success_percent", new Metric("success_percent", successPercent, "%"));
        if (success > 0) {
            metrics.put("connect_ms_avg", new Metric("connect_ms_avg", total / (double) success, "ms"));
            metrics.put("connect_ms_max", new Metric("connect_ms_max", (double) max, "ms"));
        }
        return new Outcome(success > 0 ? "HEALTHY" : "UNHEALTHY",
                success > 0 ? "TCP connect succeeded" : "TCP connect failed",
                success > 0 ? null : "CONNECT_FAILED", metrics);
    }

    private Outcome http(MonitorProbe probe, JsonNode config) throws Exception {
        URI uri = URI.create(config.path("url").asText(probe.getTarget()));
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            return new Outcome("FAILED", "Only http/https URLs are allowed", "INVALID_URL", Map.of());
        }
        long start = System.nanoTime();
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, probe.getTimeoutSeconds())))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(Math.max(1, probe.getTimeoutSeconds())))
                        .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        long bytes = 0;
        try (InputStream body = response.body()) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while (bytes < 1024 * 1024 && (read = body.read(buffer, 0, (int) Math.min(buffer.length, 1024 * 1024 - bytes))) > 0) {
                bytes += read;
            }
        }
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        int expected = config.path("expectedStatus").asInt(0);
        boolean healthy = expected > 0 ? response.statusCode() == expected
                : response.statusCode() >= 200 && response.statusCode() < 400;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        metrics.put("status_code", new Metric("status_code", (double) response.statusCode(), "code"));
        metrics.put("response_ms", new Metric("response_ms", (double) elapsed, "ms"));
        metrics.put("body_bytes", new Metric("body_bytes", (double) bytes, "bytes"));
        return new Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                healthy ? "HTTP probe succeeded" : "Unexpected HTTP status " + response.statusCode(),
                healthy ? null : "HTTP_STATUS", metrics);
    }

    private Outcome bandwidth(MonitorProbe probe, JsonNode config) throws Exception {
        URI uri = URI.create(config.path("url").asText(probe.getTarget()));
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            return new Outcome("FAILED", "Only http/https URLs are allowed", "INVALID_URL", Map.of());
        }
        long maxBytes = Math.min(100L * 1024 * 1024, Math.max(64 * 1024, config.path("maxBytes").asLong(10 * 1024 * 1024)));
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, probe.getTimeoutSeconds()))).build();
        long start = System.nanoTime();
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(Math.max(1, probe.getTimeoutSeconds())))
                        .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        long bytes = 0;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream body = response.body()) {
            int read;
            while (bytes < maxBytes && (read = body.read(buffer, 0, (int) Math.min(buffer.length, maxBytes - bytes))) > 0) {
                bytes += read;
            }
        }
        long elapsed = Math.max(1, (System.nanoTime() - start) / 1_000_000);
        double mbps = bytes * 8.0 / 1_000_000 / (elapsed / 1000.0);
        boolean healthy = bytes > 0 && response.statusCode() >= 200 && response.statusCode() < 400;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        metrics.put("mbps", new Metric("mbps", mbps, "Mbps"));
        metrics.put("bytes", new Metric("bytes", (double) bytes, "bytes"));
        metrics.put("duration_ms", new Metric("duration_ms", (double) elapsed, "ms"));
        return new Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                healthy ? "Bandwidth probe completed" : "Bandwidth probe received no body",
                healthy ? null : "BANDWIDTH_FAILED", metrics);
    }

    private JsonNode config(String value) {
        try {
            return value == null || value.isBlank() ? json.createObjectNode() : json.readTree(value);
        } catch (Exception invalid) {
            return json.createObjectNode();
        }
    }

    private static String firstLine(String value) {
        if (value == null) return "";
        int newline = value.indexOf('\n');
        return (newline < 0 ? value : value.substring(0, newline)).trim();
    }
}
