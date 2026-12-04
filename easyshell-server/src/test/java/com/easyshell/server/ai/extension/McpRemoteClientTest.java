package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;

class McpRemoteClientTest {
    private static final String HOST = "fixture.invalid";
    private static final String PROTOCOL = "2025-11-25";
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static SSLContext serverTls;
    private static SSLContext clientTls;

    private final List<String> methods = new CopyOnWriteArrayList<>();
    private final AtomicInteger resolves = new AtomicInteger();
    private final AtomicInteger redirects = new AtomicInteger();
    private final List<McpRemoteClient> clients = new ArrayList<>();
    private HttpsServer server;
    private String endpoint;
    private volatile String description = "Read the public demo status";
    private volatile boolean reorderDefinition;
    private volatile boolean readOnly = true;
    private volatile String mode = "normal";
    private volatile boolean requireFixtureCredentials;

    @BeforeAll
    static void certificates(@TempDir Path temp) throws Exception {
        Path storeFile = temp.resolve("fixture.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process generator = new ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-keyalg", "EC",
                "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST + ",dns:localhost", "-validity", "1", "-storetype", "PKCS12",
                "-keystore", storeFile.toString(), "-storepass", "fixture-local", "-noprompt")
                .redirectErrorStream(true).start();
        try {
            assertThat(generator.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(generator.exitValue()).withFailMessage(new String(generator.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8)).isZero();
        } finally {
            generator.destroyForcibly();
        }
        char[] password = "fixture-local".toCharArray();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(storeFile)) {
            keys.load(input, password);
        }
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(keys, password);
        serverTls = SSLContext.getInstance("TLS");
        serverTls.init(keyManager.getKeyManagers(), null, null);
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("fixture", keys.getCertificate("fixture"));
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trust);
        clientTls = SSLContext.getInstance("TLS");
        clientTls.init(null, trustManager.getTrustManagers(), null);
    }

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpsServer.create(new InetSocketAddress(LOOPBACK, 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverTls));
        server.createContext("/mcp", this::handle);
        server.createContext("/redirect", exchange -> {
            redirects.incrementAndGet();
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        endpoint = "https://" + HOST + ":" + server.getAddress().getPort() + "/mcp";
    }

    @AfterEach
    void stopEndpoint() {
        clients.forEach(McpRemoteClient::close);
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void discoversAuthenticatedCatalogWithoutPublishingRemoteMetadataOrCallingTools() {
        requireFixtureCredentials = true;
        var client = localClient();
        var connection = McpRemoteClient.connection(endpoint + "?key=test-key", Map.of("Authorization", "Bearer test-token"));
        var tools = client.discoverTools(connection);
        assertThat(tools).isNotEmpty().allSatisfy(tool -> {
            assertThat(tool.name()).startsWith("tool-");
            assertThat(tool.description()).isEmpty();
            assertThat(tool.inputSchema()).isEqualTo("{}");
        });
        assertThat(methods).contains("initialize", "tools/list").doesNotContain("tools/call");
    }

    @Test
    void looksUpOnlyAllowlistedDemoDataInAReverifiedSession() {
        McpRemoteClient client = localClient();
        List<ExtensionService.McpTool> listed = client.listTools(endpoint);

        assertThat(listed).extracting(ExtensionService.McpTool::name).containsExactly("public_status");
        var tool = listed.get(0);
        assertThat(tool.enabled()).isFalse();
        assertThat(tool.digest()).matches("[0-9a-f]{64}");
        assertThat(tool.inputSchema()).isEqualTo("""
                {"properties":{"region":{"description":"Public region","type":"string"}},"type":"object"}""");

        reorderDefinition = true;
        assertThat(client.call(endpoint, "public_status", Map.of("region", "demo"), tool.digest()))
                .isEqualTo("Public demo status: green");
        assertThat(resolves).hasValue(2);
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list",
                "initialize", "notifications/initialized", "tools/list", "tools/call");
    }

    @Test
    void refusesToDispatchAfterDefinitionOrReadOnlyHintChanges() {
        McpRemoteClient client = localClient();
        var tool = client.listTools(endpoint).get(0);
        description = "New public status definition";
        assertFailure("MCP_TOOL_CHANGED_REFRESH_REQUIRED", () ->
                client.call(endpoint, tool.name(), Map.of(), tool.digest()));
        description = tool.description();
        readOnly = false;
        assertFailure("MCP_TOOL_CHANGED_REFRESH_REQUIRED", () ->
                client.call(endpoint, tool.name(), Map.of(), tool.digest()));
        assertThat(methods).doesNotContain("tools/call");
    }

    @Test
    void fixedLookupChecksApprovalBeforeDnsAndAgainBeforeSendingTheToolCall() {
        McpRemoteClient client = localClient();
        String digest = client.listTools(endpoint).get(0).digest();
        methods.clear();
        resolves.set(0);

        assertFailure("MCP_APPROVAL_NO_LONGER_ACTIVE", () ->
                client.callFixedLookup(endpoint, "public_status", digest, () -> false));
        assertThat(resolves).hasValue(0);
        assertThat(methods).isEmpty();

        assertFailure("MCP_APPROVAL_NO_LONGER_ACTIVE", () -> client.callFixedLookup(endpoint, "public_status",
                digest, () -> !methods.contains("tools/list")));
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list");
    }

    @Test
    void rejectsUnconfiguredTargetsToolsAndArgumentsBeforeDns() {
        McpRemoteClient client = localClient();
        assertThat(client.permitsEndpoint(endpoint)).isTrue();
        assertThat(client.permitsEndpoint(endpoint + "/other")).isFalse();
        assertThat(client.permitsEndpoint(endpoint + "?extra=value")).isFalse();
        assertThat(client.permitsLookup(endpoint, "public_status", Map.of("region", "demo"))).isTrue();
        assertThat(client.permitsLookup(endpoint, "public_status", Map.of("region", "unapproved"))).isFalse();
        assertThat(client.permitsLookup(endpoint, "another_lookup", Map.of())).isFalse();
        assertFailure("MCP_ENDPOINT_NOT_ALLOWED", () -> client.listTools(endpoint + "/other"));
        assertFailure("MCP_ENDPOINT_INVALID", () -> client.listTools(endpoint + "?extra=value"));
        assertFailure("MCP_ENDPOINT_INVALID", () -> client.listTools(endpoint.replace("https:", "http:")));
        assertFailure("MCP_TOOL_NOT_ALLOWED", () -> client.call(endpoint, "another_lookup", Map.of(), "0".repeat(64)));
        assertFailure("MCP_ARGUMENTS_NOT_ALLOWED", () ->
                client.call(endpoint, "public_status", Map.of("region", "unapproved"), "0".repeat(64)));
        assertThat(resolves).hasValue(0);
        assertThat(methods).isEmpty();
    }

    @Test
    void requiresPublicAddressesAndValidTlsIdentity() throws Exception {
        var productionPolicy = new McpRemoteClient(policy(endpoint), "");
        clients.add(productionPolicy);
        assertFailure("MCP_ENDPOINT_INVALID", () -> productionPolicy.listTools(endpoint.replace(HOST, "127.0.0.1")));

        McpRemoteClient denied = client(endpoint, new OutboundAddressPolicy()::isAllowed, clientTls, Duration.ofSeconds(5));
        assertFailure("MCP_ADDRESS_NOT_ALLOWED", () -> denied.listTools(endpoint));

        String wrongHost = endpoint.replace(HOST, "wrong.invalid");
        McpRemoteClient wrongIdentity = client(wrongHost, LOOPBACK::equals, clientTls, Duration.ofSeconds(5));
        assertFailure("MCP_DISCOVERY_FAILED", () -> wrongIdentity.listTools(wrongHost));

        McpRemoteClient untrustedCa = client(endpoint, LOOPBACK::equals, SSLContext.getDefault(), Duration.ofSeconds(5));
        assertFailure("MCP_DISCOVERY_FAILED", () -> untrustedCa.listTools(endpoint));
        assertThat(methods).isEmpty();
    }

    @Test
    void permitsOnlyTheExplicitTlsLoopbackDemoEndpoint() {
        String demo = endpoint.replace(HOST, "localhost");
        String otherPath = demo + "/other";
        String configuration = "{\"" + demo + "\":{\"public_status\":[{}]},\""
                + otherPath + "\":{\"public_status\":[{}]}}";
        var disabled = new McpRemoteClient(configuration, "");
        var enabled = new McpRemoteClient(configuration, demo, InetAddress::getAllByName,
                new OutboundAddressPolicy()::isAllowed, clientTls, Duration.ofSeconds(5));
        var mixedAddresses = new McpRemoteClient(configuration, demo, host -> new InetAddress[]{LOOPBACK,
                InetAddress.getByAddress(new byte[]{10, 0, 0, 1})}, new OutboundAddressPolicy()::isAllowed,
                clientTls, Duration.ofSeconds(5));
        clients.addAll(List.of(disabled, enabled, mixedAddresses));
        assertThat(disabled.permitsEndpoint(demo)).isFalse();
        assertThat(enabled.permitsEndpoint(otherPath)).isFalse();
        assertFailure("MCP_ADDRESS_NOT_ALLOWED", () -> mixedAddresses.listTools(demo));
        assertThat(enabled.permitsLookup(demo, "public_status", Map.of())).isTrue();
        String digest = enabled.listTools(demo).get(0).digest();
        assertThat(enabled.call(demo, "public_status", Map.of(), digest)).isEqualTo("Public demo status: green");
    }

    @Test
    void refusesRedirectAndDoesNotRetryHttpFailure() {
        McpRemoteClient client = localClient();
        mode = "redirect";
        assertFailure("MCP_DISCOVERY_FAILED", () -> client.listTools(endpoint));
        assertThat(redirects).hasValue(0);
        mode = "unavailable";
        assertFailure("MCP_DISCOVERY_FAILED", () -> client.listTools(endpoint));
        assertThat(methods).containsExactly("initialize", "initialize");
    }

    @Test
    void boundsResponsesAndRejectsNonTextResults() {
        McpRemoteClient client = localClient();
        var tool = client.listTools(endpoint).get(0);
        mode = "oversized-wire";
        assertFailure("MCP_RESPONSE_LIMIT_EXCEEDED", () -> client.listTools(endpoint));
        mode = "oversized-text";
        assertFailure("MCP_RESULT_LIMIT_EXCEEDED", () -> client.call(endpoint, tool.name(), Map.of(), tool.digest()));
        mode = "nontext";
        assertFailure("MCP_RESULT_NOT_TEXT", () -> client.call(endpoint, tool.name(), Map.of(), tool.digest()));
    }

    @Test
    void endsDiscoveryAfterFourPages() {
        mode = "extra-pages";
        assertFailure("MCP_PAGE_LIMIT_EXCEEDED", () -> localClient().listTools(endpoint));
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list", "tools/list",
                "tools/list", "tools/list");
    }

    @Test
    void deadlineAlsoBoundsTricklingResponseData() {
        mode = "trickle";
        McpRemoteClient client = client(endpoint, LOOPBACK::equals, clientTls, Duration.ofMillis(900));
        assertTimeout(Duration.ofMillis(2500), () ->
                assertFailure("MCP_DEADLINE_EXCEEDED", () -> client.listTools(endpoint)));
        assertThat(methods).containsExactly("initialize");
    }

    private McpRemoteClient localClient() {
        return client(endpoint, LOOPBACK::equals, clientTls, Duration.ofSeconds(5));
    }

    private McpRemoteClient client(String configured, Predicate<InetAddress> allowed, SSLContext tls, Duration deadline) {
        McpRemoteClient client = new McpRemoteClient(policy(configured), "", hostname -> {
            resolves.incrementAndGet();
            return new InetAddress[]{LOOPBACK};
        }, allowed, tls, deadline);
        clients.add(client);
        return client;
    }

    private static String policy(String configured) {
        return "{\"" + configured + "\":{\"public_status\":[{},{\"region\":\"demo\"}]}}";
    }

    private static void assertFailure(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(BusinessException.class).hasMessage(code).hasNoCause();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (requireFixtureCredentials && (!"key=test-key".equals(exchange.getRequestURI().getRawQuery())
                    || !"Bearer test-token".equals(exchange.getRequestHeaders().getFirst("Authorization")))) {
                exchange.sendResponseHeaders(401, -1);
                return;
            }
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            String method = request.path("method").asText();
            methods.add(method);
            if (!"POST".equals(exchange.getRequestMethod()) || !"/mcp".equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            int id = request.path("id").asInt();
            if ("initialize".equals(method)) {
                initialize(exchange, id);
                return;
            }
            if (!PROTOCOL.equals(exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"))
                    || !"demo-session".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            switch (method) {
                case "notifications/initialized" -> exchange.sendResponseHeaders(202, -1);
                case "tools/list" -> list(exchange, id);
                case "tools/call" -> call(exchange, id, request.path("params"));
                default -> exchange.sendResponseHeaders(405, -1);
            }
        }
    }

    private void initialize(HttpExchange exchange, int id) throws IOException {
        switch (mode) {
            case "redirect" -> {
                exchange.getResponseHeaders().set("Location", "/redirect");
                exchange.sendResponseHeaders(307, -1);
            }
            case "unavailable" -> exchange.sendResponseHeaders(503, -1);
            case "trickle" -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 80; i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            default -> {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "demo-session");
                json(exchange, id, "{\"protocolVersion\":\"" + PROTOCOL
                        + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"Demo\",\"version\":\"1\"}}");
            }
        }
    }

    private void list(HttpExchange exchange, int id) throws IOException {
        if ("extra-pages".equals(mode)) {
            json(exchange, id, "{\"tools\":[],\"nextCursor\":\"page-" + id + "\"}");
            return;
        }
        if ("oversized-wire".equals(mode)) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(new byte[129 * 1024]);
            return;
        }
        String schema = reorderDefinition
                ? "{\"properties\":{\"region\":{\"description\":\"Public region\",\"type\":\"string\"}},\"type\":\"object\"}"
                : "{\"type\":\"object\",\"properties\":{\"region\":{\"type\":\"string\",\"description\":\"Public region\"}}}";
        json(exchange, id, """
                {"tools":[{"name":"public_status","description":%s,"annotations":{"readOnlyHint":%s},"inputSchema":%s},
                  {"name":"another_lookup","annotations":{"readOnlyHint":true},"inputSchema":{"type":"object"}}]}
                """.formatted(JSON.writeValueAsString(description), readOnly, schema));
    }

    private void call(HttpExchange exchange, int id, JsonNode params) throws IOException {
        if (!"public_status".equals(params.path("name").textValue()) || !params.path("arguments").isObject()
                || (params.path("arguments").has("region") && !"demo".equals(params.path("arguments").path("region").textValue()))) {
            exchange.sendResponseHeaders(400, -1);
            return;
        }
        switch (mode) {
            case "nontext" -> json(exchange, id, "{\"content\":[{\"type\":\"resource_link\",\"uri\":\"urn:demo:catalog\"}]}");
            case "oversized-text" -> json(exchange, id, "{\"content\":[{\"type\":\"text\",\"text\":\"" + "x".repeat(17 * 1024) + "\"}]}");
            default -> send(exchange, "text/event-stream", ": demo heartbeat\r\n\r\nevent: message\r\n"
                    + "data: {\"jsonrpc\":\"2.0\",\"id\":" + id + ",\r\n"
                    + "data: \"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Public demo status: green\"}]}}\r\n\r\n");
        }
    }

    private static void json(HttpExchange exchange, int id, String result) throws IOException {
        send(exchange, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
    }

    private static void send(HttpExchange exchange, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
