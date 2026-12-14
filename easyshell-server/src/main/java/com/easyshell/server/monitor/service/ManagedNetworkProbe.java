package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.BasicHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.Closer;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Transport protection specific to server-owned network probes. */
final class ManagedNetworkProbe implements AutoCloseable {
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:\\-]{1,255}");
    private static final int MAX_DNS_WORKERS = 4;
    private static final ManagedHttpClientConnectionFactory HTTP_CONNECTIONS =
            ManagedHttpClientConnectionFactory.builder()
                    .http1Config(Http1Config.custom().setMaxLineLength(8192).setMaxHeaderCount(100).build())
                    .build();

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final HostResolver resolver;
    private final OutboundAddressPolicy addressPolicy;
    private final Supplier<TlsSocketStrategy> tlsStrategy;
    // Native DNS can ignore interruption. Limit the workers themselves and do not queue lookups.
    private final ThreadPoolExecutor dnsWorkers = new ThreadPoolExecutor(MAX_DNS_WORKERS, MAX_DNS_WORKERS,
            0, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> daemon(task, "monitor-probe-dns"));
    private final ScheduledThreadPoolExecutor httpDeadlineWorker =
            new ScheduledThreadPoolExecutor(1, task -> daemon(task, "monitor-probe-http-deadline"));

    ManagedNetworkProbe() {
        this(InetAddress::getAllByName, new OutboundAddressPolicy(), DefaultClientTlsStrategy::createDefault);
    }

    ManagedNetworkProbe(HostResolver resolver, OutboundAddressPolicy addressPolicy,
                        Supplier<TlsSocketStrategy> tlsStrategy) {
        this.resolver = resolver;
        this.addressPolicy = addressPolicy;
        this.tlsStrategy = tlsStrategy;
        httpDeadlineWorker.setRemoveOnCancelPolicy(true);
    }

    InetAddress resolve(String host, Deadline deadline)
            throws Failure, InterruptedException, UnknownHostException, SocketTimeoutException {
        if (host == null || !HOST.matcher(host).matches()) {
            throw new Failure("FAILED", "INVALID_TARGET", "Invalid managed probe host");
        }
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.equals("localhost") || name.equals("metadata.google.internal")) {
            throw protectedAddress();
        }

        deadline.remainingNanos();
        try {
            var lookup = dnsWorkers.submit(() -> resolver.resolve(host));
            try {
                InetAddress[] answer = lookup.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
                if (answer == null || answer.length == 0) throw new UnknownHostException();
                InetAddress[] addresses = answer.clone();
                if (!addressPolicy.isAllowed(addresses)) throw protectedAddress();
                // Use only one address for the entire sample, without carrying a resolver-supplied alias or scope.
                return InetAddress.getByAddress(addresses[0].getAddress());
            } finally {
                lookup.cancel(true);
            }
        } catch (RejectedExecutionException busy) {
            throw new Failure("UNKNOWN", "DNS_BUSY", "Managed probe DNS workers are busy");
        } catch (ExecutionException failed) {
            UnknownHostException unresolved = new UnknownHostException();
            unresolved.initCause(failed.getCause());
            throw unresolved;
        } catch (TimeoutException timeout) {
            throw new SocketTimeoutException("Managed probe DNS timed out");
        }
    }

    MonitorProbeExecutor.HttpSample fetch(URI uri, long limit, Deadline deadline)
            throws IOException, Failure, InterruptedException {
        String host = unwrapHost(uri.getHost());
        InetAddress address = resolve(host, deadline);
        HttpHost target = new HttpHost(uri.getScheme(), address, host, uri.getPort());
        try (Socket socket = new Socket(Proxy.NO_PROXY)) {
            // Apache uses the resolved HttpHost for the socket but retains the original Host/SNI name.
            var operator = new DefaultHttpClientConnectionOperator(proxy -> socket, null,
                    pinnedResolver(host, address), scheme -> "https".equals(scheme) ? tlsStrategy.get() : null);
            var manager = new BasicHttpClientConnectionManager(operator, HTTP_CONNECTIONS);
            Timeout timeout = Timeout.ofMilliseconds(deadline.remainingMillis());
            manager.setConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).build());
            var requestConfig = RequestConfig.custom().setAuthenticationEnabled(false)
                    .setProtocolUpgradeEnabled(false).setResponseTimeout(timeout).build();
            try (var client = HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(requestConfig)
                    .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                    .disableContentCompression().build()) {
                // An inactivity timeout alone does not bound a peer that sends small amounts continuously.
                var abort = httpDeadlineWorker.schedule(() -> Closer.closeQuietly(socket),
                        deadline.remainingNanos(), TimeUnit.NANOSECONDS);
                CloseableHttpResponse response = null;
                try {
                    response = CloseableHttpResponse.adapt(client.executeOpen(target, new HttpGet(uri), null));
                    long bytes = countBody(response.getEntity(), limit);
                    deadline.remainingNanos();
                    return new MonitorProbeExecutor.HttpSample(response.getCode(), bytes);
                } catch (IOException failure) {
                    deadline.remainingNanos();
                    throw failure;
                } finally {
                    // Close the direct socket before Apache cleanup, without draining unread bytes or waiting for TLS shutdown.
                    Closer.closeQuietly(socket);
                    if (response != null) response.close(CloseMode.IMMEDIATE);
                    abort.cancel(false);
                }
            }
        }
    }

    private static long countBody(HttpEntity entity, long limit) throws IOException {
        if (entity == null) return 0;
        InputStream input = entity.getContent();
        byte[] buffer = new byte[8192];
        long bytes = 0;
        while (bytes < limit) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, limit - bytes));
            if (read < 0) break;
            bytes += read;
        }
        return bytes;
    }

    private static DnsResolver pinnedResolver(String host, InetAddress address) {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String name) throws UnknownHostException {
                return new InetAddress[]{addressFor(name)};
            }

            @Override
            public String resolveCanonicalHostname(String name) throws UnknownHostException {
                addressFor(name);
                return host;
            }

            private InetAddress addressFor(String name) throws UnknownHostException {
                if (!host.equalsIgnoreCase(unwrapHost(name))) throw new UnknownHostException();
                return address;
            }
        };
    }

    static String unwrapHost(String host) {
        return host != null && host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1) : host;
    }

    private static Failure protectedAddress() {
        return new Failure("FAILED", "PROTECTED_ADDRESS", "Managed probe target is a protected outbound address");
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override
    public void close() {
        dnsWorkers.shutdownNow();
        // Let the deadlines of already-running requests still close their sockets.
        httpDeadlineWorker.shutdown();
    }

    static final class Failure extends Exception {
        private final String status;
        private final String code;

        Failure(String status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        MonitorProbeExecutor.Outcome outcome() {
            return new MonitorProbeExecutor.Outcome(status, getMessage(), code, Map.of());
        }
    }

    record Deadline(long expiresAtNanos) {
        static Deadline afterSeconds(int seconds) {
            return new Deadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds));
        }

        long remainingNanos() throws SocketTimeoutException {
            long remaining = expiresAtNanos - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Managed network probe timed out");
            return remaining;
        }

        int remainingMillis() throws SocketTimeoutException {
            return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos()));
        }
    }
}
