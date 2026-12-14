package com.easyshell.server.monitor.service;

import com.easyshell.server.monitor.model.MonitorProbe;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Server-side network probes. Shell execution stays on the agent and is not implemented here. */
@Component
public class MonitorProbeExecutor {
    private static final Pattern LOSS = Pattern.compile("(\\d+(?:\\.\\d+)?)%\\s+packet loss", Pattern.CASE_INSENSITIVE);
    private static final Pattern RTT = Pattern.compile("(?:rtt|round-trip)[^=]*=\\s*([\\d.]+)/([\\d.]+)/([\\d.]+)/([\\d.]+)");

    private final ObjectMapper json;
    private final ManagedNetworkProbe managedNetwork;

    @Autowired
    public MonitorProbeExecutor(ObjectMapper json) {
        this(json, new ManagedNetworkProbe());
    }

    MonitorProbeExecutor(ObjectMapper json, ManagedNetworkProbe managedNetwork) {
        this.json = json;
        this.managedNetwork = managedNetwork;
    }

    public record Metric(String key, Double value, String unit) { }

    public record Outcome(String status, String message, String errorCode,
                          Map<String, Metric> metrics) { }

    record HttpSample(int statusCode, long bytes) { }

    public Outcome execute(MonitorProbe probe) throws Exception {
        if (!probe.isManaged() || !MonitorObservation.NETWORK_KINDS.contains(probe.getKind())) {
            return execute(probe, config(probe.getConfigJson()), null);
        }

        JsonNode config;
        try {
            String raw = probe.getConfigJson();
            config = raw == null || raw.isBlank() ? json.createObjectNode()
                    : json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
        } catch (IOException invalid) {
            return new Outcome("FAILED", "Invalid managed probe configuration", "INVALID_CONFIG", Map.of());
        }
        if (config == null || !config.isObject() || config.has("url")) {
            return new Outcome("FAILED", "Managed probe configuration must be an object without a URL override",
                    "INVALID_CONFIG", Map.of());
        }
        if (probe.getTimeoutSeconds() < 1 || probe.getTimeoutSeconds() > 120) {
            return new Outcome("FAILED", "Invalid managed probe timeout", "INVALID_TIMEOUT", Map.of());
        }
        try {
            return execute(probe, config, ManagedNetworkProbe.Deadline.afterSeconds(probe.getTimeoutSeconds()));
        } catch (ManagedNetworkProbe.Failure denied) {
            return denied.outcome();
        } catch (UnknownHostException unresolved) {
            return new Outcome("UNKNOWN", "Managed probe host did not resolve", "DNS_FAILED", Map.of());
        } catch (SocketTimeoutException timeout) {
            return new Outcome("UNKNOWN", timeout.getMessage(), "TIMEOUT", Map.of());
        } catch (IOException failure) {
            return new Outcome("FAILED", "Managed network probe I/O failed", "NETWORK_IO_FAILED", Map.of());
        }
    }

    private Outcome execute(MonitorProbe probe, JsonNode config, ManagedNetworkProbe.Deadline deadline) throws Exception {
        return switch (probe.getKind()) {
            case "PING" -> ping(probe, config, deadline);
            case "TCP" -> tcp(probe, config, deadline);
            case "HTTP" -> http(probe, config, deadline);
            case "BANDWIDTH" -> bandwidth(probe, config, deadline);
            default -> new Outcome("FAILED", "Unsupported probe kind", "UNSUPPORTED_KIND", Map.of());
        };
    }

    private Outcome ping(MonitorProbe probe, JsonNode config, ManagedNetworkProbe.Deadline deadline) throws Exception {
        int count = Math.min(20, Math.max(1, config.path("count").asInt(5)));
        String timeout = String.valueOf(probe.getTimeoutSeconds());
        ProcessBuilder command;
        if (deadline == null) {
            command = new ProcessBuilder("ping", "-c", String.valueOf(count),
                    "-W", timeout, "-w", timeout, "--", probe.getTarget());
        } else {
            InetAddress address = managedNetwork.resolve(probe.getTarget(), deadline);
            long seconds = Math.max(1, TimeUnit.NANOSECONDS.toSeconds(deadline.remainingNanos()));
            command = managedPingCommand(address, count, seconds);
        }
        command.redirectErrorStream(true);
        command.environment().put("LC_ALL", "C");
        Process process = command.start();
        String output;
        try {
            boolean finished = deadline == null
                    ? process.waitFor(probe.getTimeoutSeconds() + 2L, TimeUnit.SECONDS)
                    : process.waitFor(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            if (!finished) {
                return new Outcome("UNKNOWN", "ping timed out", "TIMEOUT", Map.of());
            }
            try (InputStream in = process.getInputStream()) {
                output = new String(deadline == null ? in.readAllBytes() : in.readNBytes(8192), StandardCharsets.UTF_8);
            }
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        Map<String, Metric> metrics = new LinkedHashMap<>();
        Matcher loss = LOSS.matcher(output);
        Matcher rtt = RTT.matcher(output);
        if (process.exitValue() > 1 || !loss.find()) {
            return new Outcome("FAILED", firstLine(output), "PING_FAILED", Map.of());
        }
        double packetLoss = Double.parseDouble(loss.group(1));
        metrics.put("packet_loss_percent", new Metric("packet_loss_percent", packetLoss, "%"));
        if (rtt.find()) {
            metrics.put("rtt_min_ms", new Metric("rtt_min_ms", Double.parseDouble(rtt.group(1)), "ms"));
            metrics.put("rtt_avg_ms", new Metric("rtt_avg_ms", Double.parseDouble(rtt.group(2)), "ms"));
            metrics.put("rtt_max_ms", new Metric("rtt_max_ms", Double.parseDouble(rtt.group(3)), "ms"));
        }
        String status = process.exitValue() == 0 && packetLoss < 100 ? "HEALTHY" : "UNHEALTHY";
        return new Outcome(status, firstLine(output), process.exitValue() == 0 ? null : "PING_FAILED", metrics);
    }

    static ProcessBuilder managedPingCommand(InetAddress address, int count, long seconds) {
        String timeout = String.valueOf(seconds);
        return new ProcessBuilder("ping", "-n", "-q", "-c", String.valueOf(count),
                "-W", timeout, "-w", timeout, "--", address.getHostAddress());
    }

    private Outcome tcp(MonitorProbe probe, JsonNode config, ManagedNetworkProbe.Deadline deadline) throws Exception {
        JsonNode configuredPort = config.path("port");
        int port = deadline != null && (!configuredPort.isIntegralNumber() || !configuredPort.canConvertToInt())
                ? 0 : configuredPort.asInt(0);
        if (port < 1 || port > 65535) {
            return new Outcome("FAILED", "TCP port is invalid", "INVALID_PORT", Map.of());
        }
        int attempts = Math.min(10, Math.max(1, config.path("attempts").asInt(3)));
        InetSocketAddress address = deadline == null ? new InetSocketAddress(probe.getTarget(), port)
                : new InetSocketAddress(managedNetwork.resolve(probe.getTarget(), deadline), port);
        if (address.isUnresolved()) return new Outcome("UNKNOWN", "TCP host did not resolve", "DNS_FAILED", Map.of());
        long total = 0;
        int success = 0;
        long max = 0;
        for (int i = 0; i < attempts; i++) {
            int timeoutMs = deadline == null ? Math.max(500, probe.getTimeoutSeconds() * 1000)
                    : Math.max(1, deadline.remainingMillis() / (attempts - i));
            long start = System.nanoTime();
            try (Socket socket = deadline == null ? new Socket() : new Socket(Proxy.NO_PROXY)) {
                socket.connect(address, timeoutMs);
                long elapsed = (System.nanoTime() - start) / 1_000_000;
                success++;
                total += elapsed;
                max = Math.max(max, elapsed);
            } catch (IOException ignored) {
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

    private Outcome http(MonitorProbe probe, JsonNode config, ManagedNetworkProbe.Deadline deadline) throws Exception {
        long start = System.nanoTime();
        HttpSample response = fetch(probe, config, 1024 * 1024, HttpClient.Redirect.NORMAL, deadline);
        long elapsed = (System.nanoTime() - start) / 1_000_000;
        int expected = config.path("expectedStatus").asInt(0);
        boolean healthy = expected > 0 ? response.statusCode() == expected
                : response.statusCode() >= 200 && response.statusCode() < 400;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        metrics.put("status_code", new Metric("status_code", (double) response.statusCode(), "code"));
        metrics.put("response_ms", new Metric("response_ms", (double) elapsed, "ms"));
        metrics.put("body_bytes", new Metric("body_bytes", (double) response.bytes(), "bytes"));
        return new Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                healthy ? "HTTP probe succeeded" : "Unexpected HTTP status " + response.statusCode(),
                healthy ? null : "HTTP_STATUS", metrics);
    }

    private Outcome bandwidth(MonitorProbe probe, JsonNode config, ManagedNetworkProbe.Deadline deadline) throws Exception {
        long maxBytes = Math.min(100L * 1024 * 1024, Math.max(64 * 1024, config.path("maxBytes").asLong(10 * 1024 * 1024)));
        long start = System.nanoTime();
        HttpSample response = fetch(probe, config, maxBytes, HttpClient.Redirect.NEVER, deadline);
        long bytes = response.bytes();
        long elapsed = Math.max(1, (System.nanoTime() - start) / 1_000_000);
        double mbps = bytes * 8.0 / 1_000_000 / (elapsed / 1000.0);
        boolean healthy = bytes > 0 && response.statusCode() >= 200 && response.statusCode() < 400;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        metrics.put("mbps", new Metric("mbps", mbps, "Mbps"));
        metrics.put("bytes", new Metric("bytes", (double) bytes, "bytes"));
        metrics.put("duration_ms", new Metric("duration_ms", (double) elapsed, "ms"));
        metrics.put("success_percent", new Metric("success_percent", healthy ? 100.0 : 0.0, "%"));
        return new Outcome(healthy ? "HEALTHY" : "UNHEALTHY",
                healthy ? "Bandwidth probe completed" : "Bandwidth probe received no body",
                healthy ? null : "BANDWIDTH_FAILED", metrics);
    }

    String observationTarget(MonitorProbe probe) {
        return switch (probe.getKind()) {
            case "HTTP", "BANDWIDTH" -> probe.isManaged() ? probe.getTarget()
                    : config(probe.getConfigJson()).path("url").asText(probe.getTarget());
            case "TCP" -> {
                String host = probe.getTarget();
                yield (host.contains(":") ? "[" + host + "]" : host) + ":" + config(probe.getConfigJson()).path("port").asInt();
            }
            default -> probe.getTarget();
        };
    }

    private HttpSample fetch(MonitorProbe probe, JsonNode config, long limit,
                             HttpClient.Redirect redirects, ManagedNetworkProbe.Deadline deadline) throws Exception {
        if (deadline != null) {
            URI uri;
            try {
                uri = URI.create(probe.getTarget() == null ? "" : probe.getTarget());
            } catch (IllegalArgumentException invalid) {
                throw new ManagedNetworkProbe.Failure("FAILED", "INVALID_URL", "Invalid managed probe URL");
            }
            if (!validHttpTarget(uri) || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) {
                throw new ManagedNetworkProbe.Failure("FAILED", "INVALID_URL", "Invalid managed probe URL");
            }
            return managedNetwork.fetch(uri, limit, deadline);
        }
        URI uri = URI.create(config.path("url").asText(probe.getTarget()));
        if (!validHttpTarget(uri)) throw new IllegalArgumentException("Invalid probe URL");
        Duration timeout = Duration.ofSeconds(probe.getTimeoutSeconds());
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(redirects).build();
        var response = client.sendAsync(HttpRequest.newBuilder(uri).timeout(timeout).GET().build(),
                info -> new CountingBody(limit));
        try {
            HttpResponse<Long> sample = response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return new HttpSample(sample.statusCode(), sample.body());
        } finally {
            if (!response.isDone()) response.cancel(true);
        }
    }

    static boolean validHttpTarget(URI uri) {
        return uri.getHost() != null && uri.toString().length() <= 512
                && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && !"169.254.169.254".equals(uri.getHost()) && !"metadata.google.internal".equalsIgnoreCase(uri.getHost());
    }

    private static final class CountingBody implements HttpResponse.BodySubscriber<Long> {
        private final long limit;
        private final CompletableFuture<Long> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private long bytes;

        private CountingBody(long limit) {
            this.limit = limit;
        }

        @Override public CompletionStage<Long> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) bytes += buffer.remaining();
            if (bytes >= limit) {
                body.complete(limit);
                subscription.cancel();
            } else {
                subscription.request(1);
            }
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(bytes); }
    }

    private JsonNode config(String value) {
        try {
            JsonNode parsed = value == null || value.isBlank() ? null : json.readTree(value);
            return parsed == null ? json.createObjectNode() : parsed;
        } catch (Exception invalid) {
            return json.createObjectNode();
        }
    }

    private static String firstLine(String value) {
        if (value == null) return "";
        int newline = value.indexOf('\n');
        return (newline < 0 ? value : value.substring(0, newline)).trim();
    }

    @PreDestroy
    void shutdown() {
        managedNetwork.close();
    }
}
