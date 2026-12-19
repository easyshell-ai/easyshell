package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.util.Timeout;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static com.easyshell.server.ai.tool.WebFetchResult.Code.*;
import static com.easyshell.server.ai.tool.WebFetchResult.failure;

/**
 * Fetches web pages for the AI tools. The outbound address policy is enforced by the DNS
 * resolver that the HTTP client itself uses, so the checked address set and the connected
 * address set are identical; a second, independent lookup by Jsoup can no longer be used
 * for DNS rebinding.
 */
@Slf4j
@Component
public class WebFetchTool {

    private static final List<Pattern> DEFAULT_BLOCKED_PATTERNS = List.of(
            Pattern.compile("^localhost$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^127\\..*"),
            Pattern.compile("^10\\..*"),
            Pattern.compile("^172\\.(1[6-9]|2\\d|3[01])\\..*"),
            Pattern.compile("^192\\.168\\..*"),
            Pattern.compile("^0\\..*"),
            Pattern.compile("^::1$"),
            Pattern.compile("^169\\.254\\..*")
    );

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final AgenticConfigService configService;
    private final HostResolver hostResolver;
    private final OutboundAddressPolicy addressPolicy;
    private final ExecutorService fetchExecutor = Executors.newFixedThreadPool(8, runnable -> {
        Thread thread = new Thread(runnable, "ai-web-fetch");
        thread.setDaemon(true);
        return thread;
    });

    private volatile Semaphore concurrencyLimit;

    @Autowired
    public WebFetchTool(AgenticConfigService configService) {
        this(configService, InetAddress::getAllByName, new OutboundAddressPolicy());
    }

    WebFetchTool(AgenticConfigService configService, HostResolver hostResolver) {
        this(configService, hostResolver, new OutboundAddressPolicy());
    }

    WebFetchTool(AgenticConfigService configService, HostResolver hostResolver, OutboundAddressPolicy addressPolicy) {
        this.configService = configService;
        this.hostResolver = hostResolver;
        this.addressPolicy = addressPolicy;
    }

    @Tool(description = "获取指定 URL 的网页内容并提取纯文本。适用于用户提供了一个网址需要 AI 分析其内容的场景。支持 HTTP/HTTPS 网页。注意：返回的是提取后的纯文本，不包含 HTML 标签、脚本、样式等。")
    public String fetchUrl(
            @ToolParam(description = "要获取的完整 URL 地址，必须以 http:// 或 https:// 开头") String url) {
        return fetch(url).text();
    }

    public WebFetchResult fetch(String url) {
        if (!configService.getBoolean("ai.web.enabled", true)) {
            return failure(WEB_FETCH_DISABLED, "网络访问功能已关闭，请联系管理员启用 ai.web.enabled 配置");
        }
        if (url == null || url.isBlank()) {
            return failure(WEB_FETCH_INVALID_URL, "URL 不能为空");
        }

        String target = url.trim();
        if (!target.startsWith("http://") && !target.startsWith("https://")) {
            return failure(WEB_FETCH_INVALID_URL, "URL 格式无效，必须以 http:// 或 https:// 开头");
        }

        int timeout = Math.max(1, configService.getInt("ai.web.fetch-timeout-ms", 10_000));
        int maxSize = Math.max(1, configService.getInt("ai.web.max-body-size-bytes", 1_048_576));
        int maxRedirects = Math.max(0, configService.getInt("ai.web.max-redirects", 3));
        int maxChars = Math.max(1, configService.getInt("ai.web.max-content-chars", 8_000));

        Semaphore permits = concurrencyLimit();
        boolean acquired;
        try {
            acquired = permits.tryAcquire(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failure(WEB_FETCH_INTERRUPTED, "网页读取被中断");
        }
        if (!acquired) {
            return failure(WEB_FETCH_BUSY, "网页读取繁忙，请稍后再试");
        }

        Future<WebFetchResult> future;
        try {
            future = fetchExecutor.submit(() -> {
                try {
                    return fetchWithinBudget(target, timeout, maxSize, maxRedirects, maxChars);
                } finally {
                    // Release only when the worker really stops, including after an outer
                    // timeout leaves an uninterruptible socket read behind.
                    permits.release();
                }
            });
        } catch (RejectedExecutionException e) {
            permits.release();
            return failure(WEB_FETCH_BUSY, "网页读取繁忙，请稍后再试");
        }

        try {
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return failure(WEB_FETCH_TIMEOUT, "网页读取超时");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return failure(WEB_FETCH_INTERRUPTED, "网页读取被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.warn("Web fetch worker failed: {}", cause.getMessage());
            return failure(WEB_FETCH_FAILED, "获取网页内容失败");
        }
    }

    private WebFetchResult fetchWithinBudget(String url, int timeout, int maxSize,
                                             int maxRedirects, int maxChars) {
        PinnedDnsResolver resolver = new PinnedDnsResolver();
        try (CloseableHttpClient client = buildClient(timeout, resolver)) {
            String currentUrl = url;
            for (int hop = 0; hop <= maxRedirects; hop++) {
                URI current;
                try {
                    current = validateTarget(currentUrl);
                } catch (IllegalArgumentException e) {
                    return failure(WEB_FETCH_INVALID_URL, e.getMessage());
                }
                // Resolve and pin before connecting; the client reuses this exact set.
                resolver.resolve(hostOf(current));

                HttpGet request = new HttpGet(current);
                request.setHeader(HttpHeaders.USER_AGENT, "EasyShell-AI/1.0");

                try (CloseableHttpResponse response = client.execute(request)) {
                    int status = response.getCode();
                    if (status >= 300 && status < 400) {
                        Header location = response.getFirstHeader(HttpHeaders.LOCATION);
                        if (location == null || hop == maxRedirects) {
                            return failure(WEB_FETCH_REDIRECT_REJECTED, "安全限制：重定向次数过多或重定向目标无效");
                        }
                        URI next;
                        try {
                            next = current.resolve(location.getValue().trim());
                        } catch (Exception e) {
                            return failure(WEB_FETCH_REDIRECT_REJECTED, "安全限制：重定向目标无效");
                        }
                        if (!isHttpScheme(next) || next.getUserInfo() != null
                                || next.getHost() == null || next.getHost().isBlank()) {
                            return failure(WEB_FETCH_REDIRECT_REJECTED, "安全限制：重定向到非 HTTP(S) 地址或缺少主机名");
                        }
                        currentUrl = next.toString();
                        continue;
                    }
                    if (status >= 400) {
                        return failure(WEB_FETCH_HTTP_FAILED, "网页请求失败：HTTP " + status);
                    }

                    return extractText(response.getEntity(), currentUrl, url, maxSize, maxChars);
                }
            }
            return failure(WEB_FETCH_REDIRECT_REJECTED, "安全限制：重定向次数过多");
        } catch (BlockedAddressException e) {
            return failure(WEB_FETCH_BLOCKED, "安全限制：禁止访问内网地址 " + e.getMessage());
        } catch (UnknownHostException e) {
            return failure(WEB_FETCH_DNS_FAILED, "无法解析域名");
        } catch (SocketTimeoutException e) {
            return failure(WEB_FETCH_TIMEOUT, "网页读取超时");
        } catch (Exception e) {
            log.warn("Failed to fetch URL {}: {}", url, e.getMessage());
            return failure(WEB_FETCH_FAILED, "获取网页内容失败");
        }
    }

    private CloseableHttpClient buildClient(int timeout, DnsResolver resolver) {
        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setMaxConnTotal(4)
                .setMaxConnPerRoute(4)
                .build();
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(timeout))
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(timeout))
                .setResponseTimeout(Timeout.ofMilliseconds(timeout))
                .build();
        // No proxy: useSystemProperties() would silently route through deployment proxies.
        return HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .build();
    }

    private URI validateTarget(String raw) throws BlockedAddressException {
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("URL 格式无效");
        }
        if (!isHttpScheme(uri)) {
            throw new IllegalArgumentException("URL 格式无效，必须以 http:// 或 https:// 开头");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("安全限制：URL 不能包含用户信息");
        }
        String host = hostOf(uri);
        if (host.isBlank()) {
            throw new IllegalArgumentException("URL 格式无效，无法解析主机名");
        }
        if (isBlockedHost(host)) {
            throw new BlockedAddressException(host);
        }
        return uri;
    }

    private static boolean isHttpScheme(URI uri) {
        return uri != null && ("http".equalsIgnoreCase(uri.getScheme())
                || "https".equalsIgnoreCase(uri.getScheme()));
    }

    private static String hostOf(URI uri) {
        return normalizeHost(uri.getHost());
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim();
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private boolean isBlockedHost(String host) {
        for (Pattern pattern : DEFAULT_BLOCKED_PATTERNS) {
            if (pattern.matcher(host).matches()) {
                return true;
            }
        }
        return false;
    }

    static WebFetchResult extractText(HttpEntity entity, String currentUrl, String originalUrl,
                                      int maxBytes, int maxChars) throws IOException {
        BoundedBody body = readBounded(entity, maxBytes);
        Document doc = Jsoup.parse(body.text(), currentUrl);
        doc.select("script, style, nav, footer, header, noscript, aside, iframe, form, svg").remove();

        String bodyText = doc.body() != null ? doc.body().text() : "";
        return WebFetchResult.success(originalUrl, doc.title(), bodyText, maxChars, body.truncated());
    }

    private record BoundedBody(String text, boolean truncated) {}

    private static BoundedBody readBounded(HttpEntity entity, int maxBytes) throws IOException {
        if (entity == null) {
            return new BoundedBody("", false);
        }
        try (InputStream input = entity.getContent()) {
            if (input == null) {
                return new BoundedBody("", false);
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buffer = new byte[8192];
            int remaining = maxBytes;
            while (remaining > 0) {
                int read = input.read(buffer, 0, Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                output.write(buffer, 0, read);
                remaining -= read;
            }
            // Probe EOF at the exact limit; the extra byte is never retained or parsed.
            boolean truncated = remaining == 0 && input.read() != -1;
            return new BoundedBody(output.toString(charsetFor(entity)), truncated);
        }
    }

    private static Charset charsetFor(HttpEntity entity) {
        if (entity == null || entity.getContentType() == null) {
            return StandardCharsets.UTF_8;
        }
        try {
            return ContentType.parse(entity.getContentType()).getCharset(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    private Semaphore concurrencyLimit() {
        Semaphore current = concurrencyLimit;
        if (current == null) {
            synchronized (this) {
                current = concurrencyLimit;
                if (current == null) {
                    current = new Semaphore(Math.max(1, configService.getInt("ai.web.max-concurrency", 4)));
                    concurrencyLimit = current;
                }
            }
        }
        return current;
    }

    @PreDestroy
    void shutdown() {
        fetchExecutor.shutdownNow();
    }

    private static final class BlockedAddressException extends UnknownHostException {
        BlockedAddressException(String host) {
            super(host);
        }
    }

    /** Resolves once per host per fetch and pins the result for every connection attempt. */
    private final class PinnedDnsResolver implements DnsResolver {
        private final Map<String, InetAddress[]> resolved = new ConcurrentHashMap<>();

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            String normalized = normalizeHost(host);
            InetAddress[] cached = resolved.get(normalized);
            if (cached != null) {
                return cached;
            }
            InetAddress[] addresses = hostResolver.resolve(normalized);
            if (addresses == null || addresses.length == 0) {
                throw new BlockedAddressException(normalized);
            }
            for (InetAddress address : addresses) {
                if (!addressPolicy.isAllowed(address)) {
                    throw new BlockedAddressException(normalized);
                }
            }
            resolved.put(normalized, addresses);
            return addresses;
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            resolve(host);
            return normalizeHost(host);
        }
    }
}
