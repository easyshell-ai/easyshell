package com.easyshell.server.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentInstallScriptTest {
    @Test
    void migrationInstallerParsesAsBashAndVerifiesDestinationBeforeStoppingAgent() throws Exception {
        String script = AgentInstallScript.render("https://shell.example.test", "a".repeat(43));
        assertTrue(script.indexOf("/migration-proof?id=") < script.indexOf("systemctl stop"));
        assertTrue(script.indexOf("decision=$(migration_decision)") < script.indexOf("replace_file \"$TMP_DIR/previous-config\""));
        assertEquals(0, new ProcessBuilder("bash", "-n", "-c", script).inheritIO().start().waitFor());
    }

    @Test
    void renderedInstallerUsesPrivatePathsAndSystemdLifecycle() {
        String script = AgentInstallScript.render("https://shell.example.test", "a".repeat(43));
        assertTrue(script.contains("BOOTSTRAP_TOKEN='a"));
        assertTrue(script.contains("X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN"));
        assertTrue(script.contains("STATE=\"$ROOT/state\""));
        assertTrue(script.contains("$STATE/bootstrap-token"));
        assertTrue(script.contains("%s/agent-token"));
        assertTrue(script.contains("$STATE/enrollment-token"));
        assertTrue(script.contains("agent.allow-insecure-http") || script.contains("allow-insecure-http: true"));
        assertTrue(script.contains("sha256sum"));
        assertTrue(script.contains("systemctl daemon-reload"));
        assertTrue(script.contains("Restart=always"));
        assertTrue(script.contains("existing installation was found"));
        assertTrue(script.contains("-lifecycle-agent-id"));
        assertTrue(script.contains("backups/lifecycle.XXXXXX"));
        assertTrue(script.indexOf("local Agent started; check the session") < script.indexOf("cat > \"$UNIT\""));
        assertFalse(script.contains("?token="));
        assertFalse(script.contains("registration-secret"));
        assertTrue(script.indexOf("new address failed the EasyShell health check") < script.indexOf("systemctl stop"));
        assertTrue(script.indexOf("agent binary checksum mismatch") < script.indexOf("systemctl stop"));
    }

    @Test
    void healthCheckAcceptsTheApiEnvelopeAndRejectsRedirectsAndUnrelatedServices() throws Exception {
        var responseStatus = new AtomicInteger(200);
        var requests = new AtomicInteger();
        var destination = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        destination.createContext("/api/health", exchange -> {
            requests.incrementAndGet();
            int status = responseStatus.get();
            if (exchange.getRequestHeaders().containsKey("Authorization")
                    || exchange.getRequestHeaders().containsKey("X-EasyShell-Bootstrap")) status = 400;
            if (status == 302) exchange.getResponseHeaders().set("Location", "/api/health");
            byte[] body = (status == 201 ? "{\"status\":\"UP\"}" :
                    "{\"code\":200,\"message\":\"success\",\"data\":\"EasyShell Server is running\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status == 201 ? 200 : status, body.length);
            try (var stream = exchange.getResponseBody()) { stream.write(body); }
        });
        destination.start();
        try {
            String check = AgentInstallScript.checkServerCommand("http://127.0.0.1:" + destination.getAddress().getPort());
            assertEquals(0, runProbe(check));
            responseStatus.set(302);
            assertNotEquals(0, runProbe(check));
            responseStatus.set(201);
            assertNotEquals(0, runProbe(check));
            assertEquals(3, requests.get());
        } finally {
            destination.stop(0);
        }
    }

    private static int runProbe(String command) throws Exception {
        var process = new ProcessBuilder("sh", "-c", command).start();
        assertTrue(process.waitFor(15, TimeUnit.SECONDS));
        return process.exitValue();
    }
}
