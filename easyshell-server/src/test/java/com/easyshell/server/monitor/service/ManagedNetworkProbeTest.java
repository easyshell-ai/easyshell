package com.easyshell.server.monitor.service;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.monitor.model.MonitorProbe;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class ManagedNetworkProbeTest {
    private static final String HOST = "probe.test";
    private static final byte[] LOOPBACK = {127, 0, 0, 1};
    private static final OutboundAddressPolicy LOOPBACK_FIXTURE_POLICY = new OutboundAddressPolicy() {
        @Override
        public boolean isAllowed(InetAddress address) {
            return address.isLoopbackAddress();
        }
    };

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "BANDWIDTH", "TCP", "PING"})
    void rejectsProtectedAnswersForAllManagedKinds(String kind) throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        try (var transport = new ManagedNetworkProbe(host -> {
            resolutions.incrementAndGet();
            return new InetAddress[]{InetAddress.getByAddress(new byte[]{8, 8, 8, 8}), loopback()};
        }, new OutboundAddressPolicy(), DefaultClientTlsStrategy::createDefault)) {
            var result = executor(transport).execute(probe(kind, target(kind), "{\"port\":443}"));

            assertThat(result.status()).isEqualTo("FAILED");
            assertThat(result.errorCode()).isEqualTo("PROTECTED_ADDRESS");
            assertThat(result.metrics()).isEmpty();
            assertThat(resolutions.get()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "BANDWIDTH", "TCP", "PING"})
    void rejectsUrlFieldEvenWhenNullBeforeResolvingAnything(String kind) throws Exception {
        try (var transport = fixture(host -> {
            throw new AssertionError("Unexpected DNS query");
        })) {
            var executor = executor(transport);
            var probe = probe(kind, target(kind), "{\"url\":null,\"port\":443}");
            var result = executor.execute(probe);
            assertThat(result.errorCode()).isEqualTo("INVALID_CONFIG");
            assertThat(result.metrics()).isEmpty();
            assertThat(executor.observationTarget(probe)).isEqualTo(
                    "TCP".equals(kind) ? HOST + ":443" : target(kind));
        }
    }

    @Test
    void usesOneDnsAnswerAndPreservesHostButDoesNotFollowRedirects() throws Exception {
        HttpServer server = httpServer();
        AtomicInteger resolutions = new AtomicInteger();
        AtomicInteger redirectHits = new AtomicInteger();
        AtomicReference<String> hostHeader = new AtomicReference<>();
        server.createContext("/selected", exchange -> {
            hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
            exchange.getResponseHeaders().set("Location", "/redirect");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/redirect", exchange -> {
            redirectHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try (var transport = fixture(host -> {
            assertThat(host).isEqualTo(HOST);
            assertThat(resolutions.incrementAndGet()).isEqualTo(1);
            return new InetAddress[]{loopback()};
        })) {
            var result = executor(transport).execute(probe("HTTP", url("http", server, "/selected"),
                    "{\"expectedStatus\":302}"));

            assertThat(result.status()).isEqualTo("HEALTHY");
            assertThat(result.metrics().get("status_code").value()).isEqualTo(302.0);
            assertThat(hostHeader.get()).isEqualTo(HOST + ":" + server.getAddress().getPort());
            assertThat(redirectHits.get()).isZero();
            assertThat(resolutions.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void manualHttpStillUsesAnOverrideAndFollowsRedirects() throws Exception {
        HttpServer server = httpServer();
        server.createContext("/override", exchange -> {
            exchange.getResponseHeaders().set("Location", "/endpoint");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/endpoint", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try (var transport = fixture(host -> {
            throw new AssertionError("Manual requests must not use the managed resolver");
        })) {
            String override = "http://127.0.0.1:" + server.getAddress().getPort() + "/override";
            var probe = probe("HTTP", "http://127.0.0.1/unused", "{\"url\":\"" + override + "\"}");
            probe.setManaged(false);
            var executor = executor(transport);

            assertThat(executor.execute(probe).metrics().get("status_code").value()).isEqualTo(204.0);
            assertThat(executor.observationTarget(probe)).isEqualTo(override);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tlsSendsOriginalSniAndChecksCertificateAgainstTheOriginalName(@TempDir Path temp) throws Exception {
        KeyStore keys = fixtureKeyStore(temp);
        char[] password = "changeit".toCharArray();
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(keys, password);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManager.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(loopback(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        AtomicReference<List<?>> sni = new AtomicReference<>();
        server.createContext("/", exchange -> {
            var session = (ExtendedSSLSession) ((HttpsExchange) exchange).getSSLSession();
            sni.set(session.getRequestedServerNames());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(keys);
        SSLContext clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, trustManager.getTrustManagers(), null);
        server.start();
        try (var transport = new ManagedNetworkProbe(host -> new InetAddress[]{loopback()}, LOOPBACK_FIXTURE_POLICY,
                () -> new DefaultClientTlsStrategy(clientContext))) {
            var executor = executor(transport);
            var target = url("https", server, "/");

            assertThat(executor.execute(probe("HTTP", target, "{}")).status()).isEqualTo("HEALTHY");
            assertThat(sni.get()).isEqualTo(List.of(new SNIHostName(HOST)));
            assertThat(executor.execute(probe("HTTP", target.replace(HOST, "wrong.test"), "{}")).errorCode())
                    .isEqualTo("NETWORK_IO_FAILED");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tcpConnectsOnlyToThePinnedAddressAndKeepsTheAttemptCap() throws Exception {
        AtomicInteger resolutions = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 20, loopback());
             var transport = fixture(host -> {
                 assertThat(host).isEqualTo(HOST);
                 assertThat(resolutions.incrementAndGet()).isEqualTo(1);
                 return new InetAddress[]{loopback()};
             })) {
            server.setSoTimeout(250);
            var result = executor(transport).execute(probe("TCP", HOST,
                    "{\"port\":" + server.getLocalPort() + ",\"attempts\":100}"));

            assertThat(result.status()).isEqualTo("HEALTHY");
            assertThat(result.metrics().get("success_percent").value()).isEqualTo(100.0);
            assertThat(resolutions.get()).isEqualTo(1);
            for (int i = 0; i < 10; i++) {
                server.accept().close();
            }
            assertThatThrownBy(server::accept).isInstanceOf(SocketTimeoutException.class);
        }
    }

    @Test
    void pingUsesOnlyANumericAddressAndDoesNotPerformReverseDns() throws Exception {
        InetAddress namedLoopback = InetAddress.getByAddress(HOST, LOOPBACK);
        assertThat(MonitorProbeExecutor.managedPingCommand(namedLoopback, 4, 2).command())
                .containsExactly("ping", "-n", "-q", "-c", "4", "-W", "2", "-w", "2", "--", "127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", "BANDWIDTH"})
    void stopsAtTheBodyCapWithoutDrainingTheRest(String kind) throws Exception {
        int cap = "HTTP".equals(kind) ? 1024 * 1024 : 64 * 1024;
        HttpServer server = httpServer();
        CountDownLatch finished = new CountDownLatch(1);
        server.createContext("/stream", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, cap * 2L);
                exchange.getResponseBody().write(new byte[cap]);
                exchange.getResponseBody().flush();
                await(finished);
            }
        });
        server.start();
        try (var transport = fixture(host -> new InetAddress[]{loopback()})) {
            var result = executor(transport).execute(probe(kind, url("http", server, "/stream"), "{\"maxBytes\":1}"));

            assertThat(result.status()).isEqualTo("HEALTHY");
            String metric = "HTTP".equals(kind) ? "body_bytes" : "bytes";
            assertThat(result.metrics().get(metric).value()).isEqualTo((double) cap);
        } finally {
            finished.countDown();
            server.stop(0);
        }
    }

    @Test
    void activeSlowBodyCannotExtendTheOverallTimeout() throws Exception {
        HttpServer server = httpServer();
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                do {
                    exchange.getResponseBody().write('a');
                    exchange.getResponseBody().flush();
                    writes.incrementAndGet();
                } while (!finished.await(50, TimeUnit.MILLISECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var transport = fixture(host -> new InetAddress[]{loopback()})) {
            var probe = probe("HTTP", url("http", server, "/slow"), "{}");
            probe.setTimeoutSeconds(1);
            var result = assertTimeout(Duration.ofSeconds(3), () -> executor(transport).execute(probe));

            assertThat(result.errorCode()).isEqualTo("TIMEOUT");
            assertThat(result.metrics()).isEmpty();
            assertThat(writes.get()).isGreaterThan(1);
        } finally {
            finished.countDown();
            server.stop(0);
        }
    }

    @Test
    void stalledDnsCannotKeepTheProbeWaiting() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try (var transport = fixture(host -> {
            await(release);
            throw new UnknownHostException();
        })) {
            var probe = probe("TCP", HOST, "{\"port\":443}");
            probe.setTimeoutSeconds(1);
            var result = assertTimeout(Duration.ofSeconds(3), () -> executor(transport).execute(probe));

            assertThat(result.status()).isEqualTo("UNKNOWN");
            assertThat(result.errorCode()).isEqualTo("TIMEOUT");
            assertThat(result.metrics()).isEmpty();
        } finally {
            release.countDown();
        }
    }

    private static ManagedNetworkProbe fixture(ManagedNetworkProbe.HostResolver resolver) {
        return new ManagedNetworkProbe(resolver, LOOPBACK_FIXTURE_POLICY, DefaultClientTlsStrategy::createDefault);
    }

    private static MonitorProbeExecutor executor(ManagedNetworkProbe transport) {
        return new MonitorProbeExecutor(new ObjectMapper(), transport);
    }

    private static MonitorProbe probe(String kind, String target, String config) {
        var probe = new MonitorProbe();
        probe.setManaged(true);
        probe.setKind(kind);
        probe.setTarget(target);
        probe.setConfigJson(config);
        probe.setTimeoutSeconds(5);
        return probe;
    }

    private static String target(String kind) {
        return switch (kind) {
            case "HTTP", "BANDWIDTH" -> "https://" + HOST + "/";
            default -> HOST;
        };
    }

    private static InetAddress loopback() throws UnknownHostException {
        return InetAddress.getByAddress(LOOPBACK);
    }

    private static HttpServer httpServer() throws IOException {
        return HttpServer.create(new InetSocketAddress(loopback(), 0), 0);
    }

    private static String url(String scheme, HttpServer server, String path) {
        return scheme + "://" + HOST + ":" + server.getAddress().getPort() + path;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static KeyStore fixtureKeyStore(Path temp) throws Exception {
        Path keystore = temp.resolve("probe.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "probe", "-keyalg", "EC",
                "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST, "-validity", "2",
                "-keystore", keystore.toString(), "-storetype", "PKCS12", "-storepass", "changeit", "-noprompt")
                .redirectErrorStream(true).start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).withFailMessage(new String(process.getInputStream().readAllBytes())).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keystore)) {
            keys.load(input, "changeit".toCharArray());
        }
        return keys;
    }
}
