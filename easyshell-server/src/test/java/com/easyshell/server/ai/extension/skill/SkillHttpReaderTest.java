package com.easyshell.server.ai.extension.skill;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.easyshell.server.ai.extension.skill.SkillImportServiceTest.assertFailure;
import static org.assertj.core.api.Assertions.assertThat;

class SkillHttpReaderTest {
    @Test
    void policyRejectsMixedPrivateAndPublicDnsAnswers() throws Exception {
        var publicIp = InetAddress.getByName("8.8.8.8");
        assertThat(SkillHttpReader.allowedAddresses(new InetAddress[]{publicIp})).isTrue();
        for (String blocked : new String[]{"127.0.0.1", "169.254.169.254", "10.0.0.7", "::1", "fc00::1",
                "::ffff:127.0.0.1", "64:ff9b::7f00:1", "2002:7f00:1::"}) {
            assertThat(SkillHttpReader.allowedAddresses(new InetAddress[]{publicIp, InetAddress.getByName(blocked)}))
                    .as(blocked).isFalse();
        }
    }

    @Test
    void verifiesTlsOnThePinnedAddressAndBoundsResponses(@TempDir Path temp) throws Exception {
        String host = "skill-fixture.invalid";
        var tls = tls(host, temp);
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        HttpsServer server = HttpsServer.create(new InetSocketAddress(loopback, 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.server()));
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger resolutions = new AtomicInteger();
        byte[] text = "local skill\n".getBytes(StandardCharsets.UTF_8);
        server.createContext("/document", exchange -> {
            reads.incrementAndGet();
            exchange.sendResponseHeaders(200, text.length);
            try (var body = exchange.getResponseBody()) {
                body.write(text);
            }
        });
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().set("Location", "/document");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/chunked", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write(text);
            }
        });
        server.start();
        var reader = new SkillHttpReader(ignored -> {
            resolutions.incrementAndGet();
            return new InetAddress[]{loopback};
        }, addresses -> addresses.length == 1 && loopback.equals(addresses[0]),
                ClientTlsStrategyBuilder.create().setSslContext(tls.client()).buildClassic());

        try {
            URI origin = URI.create("https://" + host + ":" + server.getAddress().getPort() + "/");
            assertThat(read(reader, origin, "document", 64)).isEqualTo(text);
            assertThat(resolutions.get()).isEqualTo(1);
            assertFailure(() -> read(reader, origin, "redirect", 64), "SKILL_SOURCE_HTTP_ERROR");
            assertThat(reads.get()).isEqualTo(1);
            assertFailure(() -> read(reader, origin, "chunked", 4), "SKILL_IMPORT_TOO_LARGE");
            URI wrongHost = URI.create(origin.toString().replace(host, "wrong-fixture.invalid"));
            assertFailure(() -> read(reader, wrongHost, "document", 64), "SKILL_SOURCE_UNAVAILABLE");
            assertThat(reads.get()).isEqualTo(1);
            assertFailure(() -> reader.read(origin, wrongHost, "text/plain", 64, deadline()), "SKILL_SOURCE_URL_INVALID");
            assertFailure(() -> reader.read(origin, origin, "text/plain", 64, System.nanoTime()), "SKILL_SOURCE_TIMEOUT");
        } finally {
            reader.close();
            server.stop(0);
        }
    }

    private static byte[] read(SkillHttpReader reader, URI origin, String path, int limit) {
        return reader.read(origin, origin.resolve(path), "text/plain", limit, deadline());
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
    }

    private static TlsContexts tls(String host, Path temp) throws Exception {
        Path file = temp.resolve("fixture.p12");
        String password = "fixture-local";
        Process generator = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "fixture", "-keyalg", "EC", "-dname", "CN=" + host, "-ext", "SAN=dns:" + host,
                "-validity", "1", "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", password, "-noprompt")
                .redirectErrorStream(true).start();
        try {
            assertThat(generator.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(generator.exitValue()).withFailMessage(new String(generator.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8)).isZero();
        } finally {
            generator.destroyForcibly();
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var stream = Files.newInputStream(file)) {
            keys.load(stream, password.toCharArray());
        }
        var manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        manager.init(keys, password.toCharArray());
        SSLContext server = SSLContext.getInstance("TLS");
        server.init(manager.getKeyManagers(), null, null);

        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
        var trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trust);
        SSLContext client = SSLContext.getInstance("TLS");
        client.init(null, trustManager.getTrustManagers(), null);
        return new TlsContexts(server, client);
    }

    private record TlsContexts(SSLContext server, SSLContext client) { }
}
