package com.easyshell.server.ai.extension.skill;

import com.easyshell.server.ai.tool.web.CidrRange;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

@Component
final class SkillHttpReader implements SkillSourceReader {
    private static final Timeout IO_TIMEOUT = Timeout.ofSeconds(4);
    private static final long REQUEST_NANOS = TimeUnit.SECONDS.toNanos(6);
    private static final OutboundAddressPolicy PUBLIC_ADDRESSES = new OutboundAddressPolicy();
    private static final CidrRange GLOBAL_IPV6 = CidrRange.parse("2000::/3");
    private static final List<CidrRange> BLOCKED_IPV6_TRANSITION = List.of(
            CidrRange.parse("2001::/23"), CidrRange.parse("2002::/16"), CidrRange.parse("3fff::/20"));

    private final HostLookup lookup;
    private final Predicate<InetAddress[]> addressPolicy;
    private final TlsSocketStrategy tls;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new Thread(runnable, "skill-source-reader");
                thread.setDaemon(true);
                return thread;
            });

    SkillHttpReader() {
        this(InetAddress::getAllByName, SkillHttpReader::allowedAddresses, null);
    }

    SkillHttpReader(HostLookup lookup, Predicate<InetAddress[]> addressPolicy, TlsSocketStrategy tls) {
        this.lookup = lookup;
        this.addressPolicy = addressPolicy;
        this.tls = tls;
    }

    @Override
    public byte[] read(URI origin, URI target, String accept, int limit, long deadline) {
        requireSameOrigin(origin, target);
        long remaining = Math.min(REQUEST_NANOS, deadline - System.nanoTime());
        if (remaining <= 0) throw timeout();

        HttpGet request = new HttpGet(target);
        request.setHeader(HttpHeaders.ACCEPT, accept);
        request.setHeader(HttpHeaders.ACCEPT_ENCODING, "identity");
        request.setHeader(HttpHeaders.USER_AGENT, "EasyShell-Skill-Import/1.0");
        Future<byte[]> pending;
        try {
            pending = workers.submit(() -> execute(origin.getHost(), request, limit));
        } catch (RejectedExecutionException e) {
            throw new BusinessException(503, "SKILL_SOURCE_BUSY", "SKILL_SOURCE_BUSY");
        }
        try {
            return pending.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            request.cancel();
            pending.cancel(true);
            throw timeout();
        } catch (InterruptedException e) {
            request.cancel();
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "SKILL_SOURCE_INTERRUPTED", "SKILL_SOURCE_INTERRUPTED");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BusinessException business) throw business;
            throw upstream("SKILL_SOURCE_UNAVAILABLE");
        }
    }

    private byte[] execute(String host, HttpGet request, int limit) throws IOException {
        PinnedDns resolver = new PinnedDns(host);
        // Force policy evaluation even if the HTTP stack bypasses DNS for a literal target.
        resolver.resolve(host);
        var managerBuilder = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder()
                        .http1Config(Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8_192).build())
                        .build())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(IO_TIMEOUT)
                        .setSocketTimeout(IO_TIMEOUT).build());
        if (tls != null) managerBuilder.setTlsSocketStrategy(tls);
        try (var manager = managerBuilder.build();
             var client = HttpClients.custom().setConnectionManager(manager).setConnectionManagerShared(true)
                     .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(IO_TIMEOUT)
                             .setConnectionRequestTimeout(IO_TIMEOUT).setAuthenticationEnabled(false).build())
                     .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                     .disableContentCompression().build()) {
            var response = CloseableHttpResponse.adapt(client.executeOpen(null, request, null));
            try {
                if (response.getCode() != 200 || response.getEntity() == null) {
                    throw upstream("SKILL_SOURCE_HTTP_ERROR");
                }
                var entity = response.getEntity();
                String encoding = entity.getContentEncoding();
                String type = entity.getContentType();
                if (encoding != null && !encoding.equalsIgnoreCase("identity") || type != null
                        && type.toLowerCase(Locale.ROOT).startsWith("text/html")) {
                    throw upstream("SKILL_SOURCE_CONTENT_INVALID");
                }
                if (entity.getContentLength() > limit) throw SkillDocument.invalid("SKILL_IMPORT_TOO_LARGE");
                byte[] result = entity.getContent().readNBytes(limit + 1);
                if (result.length > limit) throw SkillDocument.invalid("SKILL_IMPORT_TOO_LARGE");
                return result;
            } finally {
                // Do not drain a partial or rejected entity. Each request has its own connection manager.
                response.close(CloseMode.IMMEDIATE);
            }
        }
    }

    static void requireSameOrigin(URI origin, URI target) {
        if (!"https".equalsIgnoreCase(target.getScheme()) || target.getHost() == null
                || !target.getHost().equalsIgnoreCase(origin.getHost()) || effectivePort(origin) != effectivePort(target)
                || target.getRawUserInfo() != null || target.getRawQuery() != null || target.getRawFragment() != null) {
            throw SkillDocument.invalid("SKILL_SOURCE_URL_INVALID");
        }
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() < 0 ? 443 : uri.getPort();
    }

    static boolean allowedAddresses(InetAddress[] addresses) {
        if (!PUBLIC_ADDRESSES.isAllowed(addresses)) return false;
        for (InetAddress address : addresses) {
            if (address.getAddress().length == 16 && (!GLOBAL_IPV6.contains(address)
                    || BLOCKED_IPV6_TRANSITION.stream().anyMatch(range -> range.contains(address)))) return false;
        }
        return true;
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
    }

    private static BusinessException timeout() {
        return new BusinessException(504, "SKILL_SOURCE_TIMEOUT", "SKILL_SOURCE_TIMEOUT");
    }

    private static BusinessException upstream(String error) {
        return new BusinessException(502, error, error);
    }

    @FunctionalInterface
    interface HostLookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final class PinnedDns implements DnsResolver {
        private final String originHost;
        private InetAddress pinned;

        private PinnedDns(String originHost) {
            this.originHost = originHost;
        }

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (!originHost.equalsIgnoreCase(host)) throw new UnknownHostException();
            if (pinned == null) {
                InetAddress[] addresses = lookup.resolve(originHost);
                if (!addressPolicy.test(addresses)) throw SkillDocument.invalid("SKILL_SOURCE_ADDRESS_DENIED");
                // The socket connects to one of the checked answers without another lookup or address fallback.
                pinned = addresses[0];
            }
            return new InetAddress[]{pinned};
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            resolve(host);
            return originHost;
        }
    }
}
