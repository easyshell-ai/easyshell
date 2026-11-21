package com.easyshell.server.ai.service;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.tool.web.CidrRange;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Outbound policy for model connections. Public addresses follow the same explicit
 * reserved/private CIDR table as web fetch; private/reserved targets are denied unless the
 * operator lists them in {@link #ALLOWLIST_KEY}. The web-fetch policy itself never reads
 * this allowlist.
 *
 * <p>Ollama and provider model discovery use an Apache HttpClient {@link DnsResolver} so the
 * checked address set is the set the client connects to. Spring AI 2's OpenAI and Anthropic
 * SDK clients use OkHttp; the official {@code OpenAiHttpClientBuilderCustomizer} /
 * {@code AnthropicHttpClientBuilderCustomizer} expose interceptors, TLS, proxy and timeouts
 * but not DNS, so those calls are checked once before the model is built and then resolve
 * the host again inside OkHttp. That leaves a small DNS-rebinding window after the check.
 * Streaming WebClient requests validate the target before each exchange; Reactor Netty
 * performs its own resolution after that check, so that path has the same window.</p>
 */
@Slf4j
@Service
public class ModelOutboundPolicy {

    public static final String ALLOWLIST_KEY = "ai.model-outbound.allowlist";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 180_000;
    private static final int DISCOVERY_CONNECT_TIMEOUT_MS = 8_000;
    private static final int DISCOVERY_READ_TIMEOUT_MS = 15_000;

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final Supplier<String> allowlistConfig;
    private final HostResolver hostResolver;
    private final OutboundAddressPolicy addressPolicy;

    private volatile CachedAllowlist cachedAllowlist;
    private volatile CloseableHttpClient modelClient;
    private volatile CloseableHttpClient discoveryClient;

    @Autowired
    public ModelOutboundPolicy(AgenticConfigService configService) {
        this(() -> configService == null ? "" : configService.get(ALLOWLIST_KEY, ""),
                InetAddress::getAllByName, new OutboundAddressPolicy());
    }

    ModelOutboundPolicy(Supplier<String> allowlistConfig, HostResolver hostResolver,
                        OutboundAddressPolicy addressPolicy) {
        this.allowlistConfig = allowlistConfig == null ? () -> "" : allowlistConfig;
        this.hostResolver = hostResolver == null ? InetAddress::getAllByName : hostResolver;
        this.addressPolicy = addressPolicy == null ? new OutboundAddressPolicy() : addressPolicy;
    }

    public boolean isAllowed(InetAddress address) {
        if (address == null) {
            return false;
        }
        for (CidrRange range : allowlist()) {
            if (range.contains(address)) {
                return true;
            }
        }
        return addressPolicy.isAllowed(address);
    }

    /**
     * Resolves every address for {@code host} and rejects the whole set if any member is
     * disallowed. Apache's connection manager uses this same method as its DNS resolver.
     */
    public InetAddress[] resolveAllowed(String host) throws UnknownHostException {
        String normalized = normalizeHost(host);
        if (normalized.isBlank()) {
            throw new UnknownHostException("empty host");
        }
        InetAddress[] addresses = hostResolver.resolve(normalized);
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException(normalized);
        }
        for (InetAddress address : addresses) {
            if (!isAllowed(address)) {
                throw new ModelOutboundDeniedException(normalized);
            }
        }
        return addresses;
    }

    /** Validates a configured base URL and performs one DNS check before the model is built. */
    public void assertAllowed(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.trim());
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "模型连接地址无效");
        }
        assertAllowed(uri);
    }

    public void assertAllowed(URI uri) {
        if (uri == null || uri.getScheme() == null
                || !("http".equalsIgnoreCase(uri.getScheme())
                || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getHost().isBlank()
                || uri.getUserInfo() != null) {
            throw new BusinessException(400, "模型连接地址必须是 HTTP(S) URL 且不能包含用户信息");
        }
        String host = normalizeHost(uri.getHost());
        try {
            resolveAllowed(host);
        } catch (ModelOutboundDeniedException denied) {
            throw new BusinessException(400, "模型连接目标被出站策略拒绝：" + host
                    + "。如确需内网模型服务，请将对应 CIDR 加入 " + ALLOWLIST_KEY
                    + "（本机服务通常为 127.0.0.1/32 和 ::1/128）");
        } catch (UnknownHostException unresolved) {
            throw new BusinessException(502, "模型连接地址无法解析：" + host);
        }
    }

    /** RestClient-based model calls (Ollama) use this pinned client; no system proxy. */
    public RestClient.Builder restClientBuilder() {
        return RestClient.builder().requestFactory(
                new HttpComponentsClientHttpRequestFactory(modelClient()));
    }

    /**
     * WebClient-based streaming model calls (Ollama) validate the final request URL before
     * each exchange. Reactor Netty resolves the host again for the actual connection; that
     * is the documented remaining rebinding window.
     */
    public WebClient.Builder webClientBuilder() {
        return WebClient.builder().filter((request, next) ->
                Mono.fromRunnable(() -> assertAllowed(request.url()))
                        .subscribeOn(Schedulers.boundedElastic())
                        .then(next.exchange(request)));
    }

    /** Shared pinned client for bounded model discovery requests (redirects disabled). */
    public CloseableHttpClient discoveryClient() {
        CloseableHttpClient current = discoveryClient;
        if (current == null) {
            synchronized (this) {
                current = discoveryClient;
                if (current == null) {
                    current = buildClient(DISCOVERY_CONNECT_TIMEOUT_MS, DISCOVERY_READ_TIMEOUT_MS, false);
                    discoveryClient = current;
                }
            }
        }
        return current;
    }

    /** Parses and validates a configured allowlist value; throws on the first bad entry. */
    public static void validateAllowlist(String raw) {
        parseAllowlist(raw);
    }

    static List<CidrRange> parseAllowlist(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String text = raw.trim();
        List<String> entries = new ArrayList<>();
        if (text.startsWith("[")) {
            try {
                JsonNode array = JSON.readTree(text);
                if (!array.isArray()) {
                    throw new IllegalArgumentException("模型出站允许名单必须是 CIDR 数组");
                }
                for (JsonNode item : array) {
                    if (!item.isTextual()) {
                        throw new IllegalArgumentException("模型出站允许名单只能包含字符串 CIDR");
                    }
                    entries.add(item.asText());
                }
            } catch (IllegalArgumentException invalid) {
                throw invalid;
            } catch (Exception invalid) {
                throw new IllegalArgumentException("模型出站允许名单 JSON 无效", invalid);
            }
        } else {
            for (String entry : text.split("[,\\s]+")) {
                if (!entry.isBlank()) {
                    entries.add(entry);
                }
            }
        }
        List<CidrRange> ranges = new ArrayList<>(entries.size());
        for (String entry : entries) {
            ranges.add(CidrRange.parse(entry));
        }
        return List.copyOf(ranges);
    }

    private List<CidrRange> allowlist() {
        String raw = "";
        try {
            raw = allowlistConfig.get();
        } catch (RuntimeException unavailable) {
            log.warn("Could not read {}: {}", ALLOWLIST_KEY, unavailable.getMessage());
        }
        if (raw == null) {
            raw = "";
        }
        CachedAllowlist current = cachedAllowlist;
        if (current != null && current.raw().equals(raw)) {
            return current.ranges();
        }
        List<CidrRange> ranges;
        try {
            ranges = parseAllowlist(raw);
        } catch (IllegalArgumentException invalid) {
            // A malformed value written outside the settings API must fail closed: it opens
            // nothing, while public model endpoints continue to work.
            log.warn("Ignoring invalid {}: {}", ALLOWLIST_KEY, invalid.getMessage());
            ranges = List.of();
        }
        CachedAllowlist next = new CachedAllowlist(raw, List.copyOf(ranges));
        cachedAllowlist = next;
        return next.ranges();
    }

    private CloseableHttpClient modelClient() {
        CloseableHttpClient current = modelClient;
        if (current == null) {
            synchronized (this) {
                current = modelClient;
                if (current == null) {
                    current = buildClient(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, true);
                    modelClient = current;
                }
            }
        }
        return current;
    }

    private CloseableHttpClient buildClient(int connectTimeoutMs, int responseTimeoutMs,
                                            boolean followRedirects) {
        PoolingHttpClientConnectionManager connectionManager =
                PoolingHttpClientConnectionManagerBuilder.create()
                        .setDnsResolver(new PolicyDnsResolver())
                        .setMaxConnTotal(32)
                        .setMaxConnPerRoute(8)
                        // A narrowed allowlist must not keep using a connection that was
                        // opened while its target was still allowed.
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                                .setSocketTimeout(Timeout.ofMilliseconds(responseTimeoutMs))
                                .setTimeToLive(TimeValue.ofMinutes(5))
                                .build())
                        .build();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                .setResponseTimeout(Timeout.ofMilliseconds(responseTimeoutMs))
                .build();
        var builder = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .disableAutomaticRetries();
        if (!followRedirects) {
            builder.disableRedirectHandling();
        }
        return builder.build();
    }

    @PreDestroy
    void close() {
        closeQuietly(modelClient);
        closeQuietly(discoveryClient);
    }

    private static void closeQuietly(CloseableHttpClient client) {
        if (client == null) {
            return;
        }
        try {
            client.close();
        } catch (IOException ignored) {
            // Shutdown is best effort.
        }
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String value = host.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private record CachedAllowlist(String raw, List<CidrRange> ranges) { }

    private final class PolicyDnsResolver implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            return resolveAllowed(host);
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            resolveAllowed(host);
            return normalizeHost(host);
        }
    }

    private static final class ModelOutboundDeniedException extends UnknownHostException {
        ModelOutboundDeniedException(String host) {
            super(host);
        }
    }
}
