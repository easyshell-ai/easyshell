package com.easyshell.server.ai.knowledge.external;

import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.tool.web.CidrRange;
import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.apache.hc.core5.io.Closer;
import org.apache.hc.core5.ssl.SSLContexts;
import org.springframework.stereotype.Component;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** One direct, authenticated HTTPS exchange per approved connector lookup or trial. */
@Component
public class ConnectorTransport implements AutoCloseable {
    private static final int MAX_RESPONSE = 512 * 1024;
    private static final int PORT = 443;
    private static final Pattern HOST = Pattern.compile(
            "(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+"
                    + "[a-zA-Z](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?");
    private static final Pattern DOT_SEGMENT = Pattern.compile("/\\.{1,2}(?:/|$)");
    private static final Pattern JSON_TYPE = Pattern.compile(
            "(?i)application/json(?:\\s*;\\s*charset\\s*=\\s*(?:utf-8|\"utf-8\"))?");
    private static final Http1Config HTTP = Http1Config.custom().setMaxHeaderCount(64).setMaxLineLength(8192).build();
    private static final OutboundAddressPolicy ADDRESSES = new OutboundAddressPolicy();
    private static final CidrRange GLOBAL_IPV6 = CidrRange.parse("2000::/3");
    private static final List<CidrRange> RESERVED_IPV6 = List.of(
            CidrRange.parse("2001::/23"), CidrRange.parse("2002::/16"), CidrRange.parse("3fff::/20"));

    // Native DNS may outlive interruption. Bound the workers themselves, with no waiting queue.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "knowledge-connector");
                thread.setDaemon(true);
                return thread;
            });
    private final HostLookup lookup;
    private final Dialer dialer;
    private final SSLContext tls;
    private final long timeoutNanos;

    public ConnectorTransport() {
        this(InetAddress::getAllByName, Socket::connect, SSLContexts.createDefault(), Duration.ofSeconds(3));
    }

    ConnectorTransport(HostLookup lookup, Dialer dialer, SSLContext tls, Duration timeout) {
        this.lookup = lookup;
        this.dialer = dialer;
        this.tls = tls;
        this.timeoutNanos = timeout.toNanos();
    }

    /** Canonicalize the credential audience without resolving the name. */
    public static URI endpoint(String raw) {
        if (raw == null || raw.length() > 2048) throw invalidEndpoint();
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException malformed) {
            throw invalidEndpoint();
        }
        String host = uri.getHost();
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || !HOST.matcher(host).matches()
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(host.equals(uri.getRawAuthority()) || (host + ":443").equals(uri.getRawAuthority()))
                || !path.matches("[A-Za-z0-9._~/-]*") || path.contains("//") || DOT_SEGMENT.matcher(path).find()) {
            throw invalidEndpoint();
        }
        return URI.create("https://" + host.toLowerCase(Locale.ROOT) + (path.isEmpty() ? "/" : path));
    }

    public byte[] post(URI endpoint, Map<String, String> headers, byte[] json, OrchestrationRun run,
                       BooleanSupplier stillApproved) {
        var scope = new Scope(run, stillApproved, System.nanoTime() + timeoutNanos);
        URI target = endpoint(endpoint == null ? null : endpoint.toString());
        var request = request(target, headers, json);
        Socket socket = new Socket(Proxy.NO_PROXY);
        var task = new FutureTask<>(() -> exchange(socket, target.getHost(), request, scope));
        Runnable abort = () -> {
            task.cancel(true);
            Closer.closeQuietly(socket);
        };
        try (AutoCloseable registration = run == null ? null : run.onCancel(abort)) {
            scope.checkLive();
            workers.execute(task);
            byte[] result = task.get(Math.max(0, scope.deadline() - System.nanoTime()), TimeUnit.NANOSECONDS);
            scope.checkLive();
            return result;
        } catch (RejectedExecutionException busy) {
            throw BusinessException.coded(503, "EXTERNAL_BUSY");
        } catch (TimeoutException expired) {
            throw timeout();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw cancelled();
        } catch (CancellationException stopped) {
            throw cancelled();
        } catch (ExecutionException failed) {
            scope.checkLive();
            Throwable cause = failed.getCause();
            if (cause instanceof BusinessException stable) throw stable;
            if (cause instanceof SocketTimeoutException) throw timeout();
            if (cause instanceof UnknownHostException) throw BusinessException.coded(502, "EXTERNAL_DNS_FAILED");
            if (cause instanceof SSLException) throw BusinessException.coded(502, "EXTERNAL_TLS_FAILED");
            if (cause instanceof HttpException) throw invalidResponse();
            throw BusinessException.coded(502, "EXTERNAL_NETWORK_ERROR");
        } catch (BusinessException stable) {
            throw stable;
        } catch (Exception unavailable) {
            throw BusinessException.coded(502, "EXTERNAL_NETWORK_ERROR");
        } finally {
            abort.run();
        }
    }

    private static BasicClassicHttpRequest request(URI target, Map<String, String> headers, byte[] json) {
        if (json == null || json.length == 0 || json.length > 64 * 1024) {
            throw BusinessException.coded(400, "EXTERNAL_INVALID_REQUEST");
        }
        var request = new BasicClassicHttpRequest("POST", target.getRawPath());
        request.setHeader("Host", target.getHost());
        request.setHeader("Content-Type", "application/json");
        request.setHeader("Content-Length", json.length);
        request.setHeader("Accept", "application/json");
        request.setHeader("Accept-Encoding", "identity");
        request.setHeader("Connection", "close");
        request.setEntity(new ByteArrayEntity(json.clone(), ContentType.APPLICATION_JSON));
        if (headers == null || headers.isEmpty()) return request;
        if (headers.size() != 1) throw invalidHeaders();
        var header = headers.entrySet().iterator().next();
        String value = header.getValue();
        if (value == null || value.length() > 2048 || value.contains("${")) throw invalidHeaders();
        if ("Authorization".equalsIgnoreCase(header.getKey()) && value.matches("Bearer [A-Za-z0-9._~+/-]+=*")) {
            request.setHeader("Authorization", value);
        } else if ("X-API-Key".equalsIgnoreCase(header.getKey()) && value.matches("[!-~]+")) {
            request.setHeader("X-API-Key", value);
        } else {
            throw invalidHeaders();
        }
        return request;
    }

    private InetAddress pin(String host) throws UnknownHostException {
        InetAddress[] answers = lookup.resolve(host);
        if (answers == null || answers.length == 0 || answers.length > 16) throw new UnknownHostException();
        answers = answers.clone();
        for (InetAddress address : answers) {
            if (!ADDRESSES.isAllowed(address) || address.getAddress().length == 16
                    && (!GLOBAL_IPV6.contains(address) || RESERVED_IPV6.stream().anyMatch(range -> range.contains(address)))) {
                throw BusinessException.coded(403, "EXTERNAL_ADDRESS_DENIED");
            }
        }
        // Strip aliases and scope IDs; the socket never resolves again or tries another answer.
        return InetAddress.getByAddress(answers[0].getAddress());
    }

    private byte[] exchange(Socket socket, String host, BasicClassicHttpRequest request, Scope scope)
            throws IOException, HttpException {
        scope.requireApproval();
        InetSocketAddress address = new InetSocketAddress(pin(host), PORT);
        scope.requireApproval();
        dialer.connect(socket, address, scope.remainingMillis());
        SSLSocket secure = (SSLSocket) tls.getSocketFactory().createSocket(socket, host, PORT, true);
        byte[] result;
        try {
            var parameters = secure.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            parameters.setServerNames(List.of(new SNIHostName(host)));
            parameters.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            secure.setSSLParameters(parameters);
            secure.setSoTimeout(scope.remainingMillis());
            secure.startHandshake();

            // One HTTP/1.1 message, with no redirect, proxy, authentication, retry or decompression handlers.
            var connection = new DefaultBHttpClientConnection(HTTP);
            connection.bind(secure);
            scope.requireApproval();
            connection.sendRequestHeader(request);
            connection.sendRequestEntity(request);
            connection.flush();
            result = read(connection, connection.receiveResponseHeader());
        } finally {
            // Abort the underlying stream first. Never drain a rejected response or wait for TLS shutdown.
            Closer.closeQuietly(socket);
            Closer.closeQuietly(secure);
        }
        scope.requireApproval();
        return result;
    }

    private static byte[] read(DefaultBHttpClientConnection connection, ClassicHttpResponse response)
            throws IOException, HttpException {
        int status = response.getCode();
        if (status != 200) {
            throw switch (status) {
                case 401 -> BusinessException.coded(502, "EXTERNAL_AUTH_FAILED");
                case 403 -> BusinessException.coded(502, "EXTERNAL_FORBIDDEN");
                case 408, 504 -> timeout();
                case 429 -> BusinessException.coded(429, "EXTERNAL_RATE_LIMITED");
                case 503 -> BusinessException.coded(503, "EXTERNAL_UNAVAILABLE");
                default -> BusinessException.coded(502, status >= 300 && status < 400
                        ? "EXTERNAL_REDIRECT" : "EXTERNAL_HTTP_ERROR");
            };
        }
        if (response.containsHeader("Content-Encoding") && (response.countHeaders("Content-Encoding") != 1
                || !"identity".equalsIgnoreCase(response.getFirstHeader("Content-Encoding").getValue()))) {
            throw BusinessException.coded(502, "EXTERNAL_UNSUPPORTED_ENCODING");
        }
        if (response.countHeaders("Content-Type") != 1
                || !JSON_TYPE.matcher(response.getFirstHeader("Content-Type").getValue()).matches()
                || response.countHeaders("Content-Length") > 1
                || response.containsHeader("Transfer-Encoding") && (response.containsHeader("Content-Length")
                || response.countHeaders("Transfer-Encoding") != 1
                || !"chunked".equalsIgnoreCase(response.getFirstHeader("Transfer-Encoding").getValue()))) {
            throw invalidResponse();
        }
        connection.receiveResponseEntity(response);
        var entity = response.getEntity();
        if (entity.getContentLength() > MAX_RESPONSE) throw tooLarge();
        byte[] bytes = entity.getContent().readNBytes(MAX_RESPONSE + 1);
        if (bytes.length > MAX_RESPONSE) throw tooLarge();
        if (bytes.length == 0) throw invalidResponse();
        return bytes;
    }

    private record Scope(OrchestrationRun run, BooleanSupplier approved, long deadline) {
        void checkLive() {
            if (Thread.currentThread().isInterrupted() || run != null && run.isCancelled()) throw cancelled();
            if (System.nanoTime() - deadline >= 0) throw timeout();
        }

        int remainingMillis() {
            checkLive();
            return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        }

        void requireApproval() {
            checkLive();
            boolean allowed;
            try {
                allowed = approved != null && approved.getAsBoolean();
            } catch (RuntimeException unavailable) {
                allowed = false;
            }
            checkLive();
            if (!allowed) throw BusinessException.coded(409, "EXTERNAL_NOT_APPROVED");
        }
    }

    private static BusinessException invalidEndpoint() { return BusinessException.coded(400, "EXTERNAL_INVALID_ENDPOINT"); }
    private static BusinessException invalidHeaders() { return BusinessException.coded(400, "EXTERNAL_INVALID_HEADERS"); }
    private static BusinessException invalidResponse() { return BusinessException.coded(502, "EXTERNAL_INVALID_RESPONSE"); }
    private static BusinessException tooLarge() { return BusinessException.coded(502, "EXTERNAL_RESPONSE_TOO_LARGE"); }
    private static BusinessException timeout() { return BusinessException.coded(504, "EXTERNAL_TIMEOUT"); }
    private static BusinessException cancelled() { return BusinessException.coded(409, "EXTERNAL_CANCELLED"); }

    @Override
    @PreDestroy
    public void close() {
        workers.shutdownNow();
    }

    @FunctionalInterface
    interface HostLookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    @FunctionalInterface
    interface Dialer {
        void connect(Socket socket, InetSocketAddress address, int timeoutMillis) throws IOException;
    }
}
