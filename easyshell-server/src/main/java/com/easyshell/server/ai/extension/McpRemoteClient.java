package com.easyshell.server.ai.extension;

import com.easyshell.server.ai.tool.web.OutboundAddressPolicy;
import com.easyshell.server.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.SocketConfig;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.http.ssl.TLS;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** One pinned, bounded MCP session per discovery or lookup against an operator-trusted endpoint. */
@Component
public final class McpRemoteClient {
    private static final String VERSION = "2025-11-25";
    private static final Set<String> SUPPORTED_VERSIONS = Set.of(VERSION, "2025-06-18", "2025-03-26");
    private static final int MAX_RESPONSE = 128 * 1024;
    private static final int MAX_TEXT = 16 * 1024;
    private static final int MAX_PAGES = 4;
    private static final int MAX_TOOLS = 200;
    private static final Timeout IO_TIMEOUT = Timeout.ofSeconds(3);
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern HOST = Pattern.compile("(?=.{1,253}$)(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+[a-zA-Z](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?");
    private static final Pattern DIGEST = Pattern.compile("[a-f0-9]{64}");
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                            .maxStringLength(MAX_RESPONSE).maxNumberLength(128).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final Map<URI, Map<String, Map<String, JsonNode>>> trustedLookups;
    private final URI loopbackDemoEndpoint;
    private final HostLookup lookup;
    private final Predicate<InetAddress> allowedAddress;
    private final SSLContext tls;
    private final Duration deadline;
    // A native DNS lookup can outlast cancellation. It must not be able to consume unbounded workers.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "extension-mcp");
                thread.setDaemon(true);
                return thread;
            });

    /** Setting format: {"https://status.example/mcp":{"status":[{}],"catalog":[{"id":"demo"}]}}. */
    @Autowired
    public McpRemoteClient(@Value("${easyshell.extension.mcp.trusted-lookups:}") String configuration,
            @Value("${easyshell.extension.mcp.loopback-demo-endpoint:}") String loopbackDemoEndpoint) {
        this(configuration, loopbackDemoEndpoint, InetAddress::getAllByName, new OutboundAddressPolicy()::isAllowed,
                SSLContexts.createSystemDefault(), Duration.ofSeconds(10));
    }

    McpRemoteClient(String configuration, String loopbackDemoEndpoint, HostLookup lookup, Predicate<InetAddress> allowedAddress,
            SSLContext tls, Duration deadline) {
        this.trustedLookups = parsePolicy(configuration);
        this.loopbackDemoEndpoint = parseLoopbackDemoEndpoint(loopbackDemoEndpoint);
        this.lookup = lookup;
        this.allowedAddress = allowedAddress;
        this.tls = tls;
        this.deadline = deadline;
    }

    /** Checks deployment policy without resolving or connecting to the endpoint. */
    public boolean permitsEndpoint(String endpoint) {
        try {
            policyFor(endpointUri(endpoint));
            return true;
        } catch (BusinessException denied) {
            return false;
        }
    }

    /** Checks the exact lookup and arguments without performing a network request. */
    public boolean permitsLookup(String endpoint, String toolName, Map<String, Object> arguments) {
        try {
            approvedArguments(policyFor(endpointUri(endpoint)), toolName, arguments);
            return true;
        } catch (BusinessException denied) {
            return false;
        }
    }

    public List<ExtensionService.McpTool> listTools(String endpoint) {
        URI uri = endpointUri(endpoint);
        Map<String, Map<String, JsonNode>> policy = policyFor(uri);
        return run(uri, session -> session.listTools(policy.keySet()), "MCP_DISCOVERY_FAILED");
    }

    /** Public HTTPS metadata discovery only; this route has no tools/call capability. */
    List<ExtensionService.McpTool> discoverTools(Connection connection) {
        if (isLocalhost(connection.endpoint())) throw new BusinessException(403, "MCP_ENDPOINT_NOT_ALLOWED");
        return run(connection, session -> session.listTools(null), "MCP_DISCOVERY_FAILED", () -> true);
    }

    record Connection(URI endpoint, String query, Map<String, String> headers) {
        boolean authenticated() { return query != null || !headers.isEmpty(); }
        @Override public String toString() { return "MCP connection (details omitted)"; }
    }

    static Connection connection(String raw, Map<String, String> headers) {
        if (raw == null || raw.length() > 4096) throw new BusinessException(400, "MCP_ENDPOINT_INVALID");
        String value = raw.strip();
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException invalid) { throw new BusinessException(400, "MCP_ENDPOINT_INVALID"); }
        if (uri.getRawFragment() != null) throw new BusinessException(400, "MCP_ENDPOINT_INVALID");
        String query = uri.getRawQuery();
        URI endpoint = endpointUri(query == null ? value : value.substring(0, value.indexOf('?')));
        var safe = new java.util.TreeMap<String, String>();
        if (headers != null) {
            if (headers.size() > 2) throw new BusinessException(400, "MCP_HEADERS_UNSUPPORTED");
            headers.forEach((name, header) -> {
                String key = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
                if (!Set.of("authorization", "x-api-key").contains(key) || header == null || header.isBlank()
                        || header.length() > 2048 || !header.matches("[ -~]+") || header.contains("${")
                        || safe.putIfAbsent(key, header) != null) throw new BusinessException(400, "MCP_HEADERS_UNSUPPORTED");
            });
        }
        return new Connection(endpoint, query == null || query.isEmpty() ? null : query, Map.copyOf(safe));
    }

    public String call(String endpoint, String toolName, Map<String, Object> arguments, String expectedDigest) {
        return call(endpoint, toolName, arguments, expectedDigest, () -> true);
    }

    String callFixedLookup(String endpoint, String toolName, String expectedDigest, BooleanSupplier stillApproved) {
        return call(endpoint, toolName, Map.of(), expectedDigest, stillApproved);
    }

    private String call(String endpoint, String toolName, Map<String, Object> arguments, String expectedDigest,
                        BooleanSupplier stillApproved) {
        URI uri = endpointUri(endpoint);
        Map<String, Map<String, JsonNode>> policy = policyFor(uri);
        JsonNode approved = approvedArguments(policy, toolName, arguments);
        if (expectedDigest == null || !DIGEST.matcher(expectedDigest).matches()) {
            throw changed();
        }
        return run(uri, session -> {
            boolean unchanged = session.listTools(policy.keySet()).stream()
                    .anyMatch(tool -> tool.name().equals(toolName) && tool.digest().equals(expectedDigest));
            if (!unchanged) {
                throw changed();
            }
            ObjectNode params = JSON.createObjectNode().put("name", toolName);
            params.set("arguments", approved);
            return textResult(session.request("tools/call", params));
        }, "MCP_CALL_FAILED", stillApproved);
    }

    private static JsonNode approvedArguments(Map<String, Map<String, JsonNode>> policy, String toolName,
            Map<String, Object> arguments) {
        if (toolName == null || !policy.containsKey(toolName)) {
            throw new BusinessException(403, "MCP_TOOL_NOT_ALLOWED");
        }
        // Compare caller data against the allowlist so the caller can send the trusted copy.
        JsonNode approved = policy.get(toolName).get(argumentKey(arguments));
        if (approved == null) {
            throw new BusinessException(403, "MCP_ARGUMENTS_NOT_ALLOWED");
        }
        return approved;
    }

    private static String textResult(JsonNode result) {
        if (result.has("isError") && !result.path("isError").equals(JSON.getNodeFactory().booleanNode(false))) {
            throw new BusinessException(502, "MCP_REMOTE_TOOL_ERROR");
        }
        JsonNode content = result.path("content");
        if (!content.isArray() || result.has("structuredContent")) {
            throw new BusinessException(502, "MCP_RESULT_NOT_TEXT");
        }
        StringBuilder text = new StringBuilder();
        int bytes = 0;
        for (JsonNode part : content) {
            if (!part.isObject() || !"text".equals(part.path("type").textValue()) || !part.path("text").isTextual()) {
                throw new BusinessException(502, "MCP_RESULT_NOT_TEXT");
            }
            String value = part.path("text").textValue();
            bytes += value.getBytes(StandardCharsets.UTF_8).length + (text.isEmpty() ? 0 : 1);
            if (bytes > MAX_TEXT) {
                throw new BusinessException(413, "MCP_RESULT_LIMIT_EXCEEDED");
            }
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append(value);
        }
        return text.toString();
    }

    private <T> T run(URI endpoint, Operation<T> operation, String failureCode) {
        return run(endpoint, operation, failureCode, () -> true);
    }

    private <T> T run(URI endpoint, Operation<T> operation, String failureCode, BooleanSupplier stillApproved) {
        return run(new Connection(endpoint, null, Map.of()), operation, failureCode, stillApproved);
    }

    private <T> T run(Connection connection, Operation<T> operation, String failureCode, BooleanSupplier stillApproved) {
        long stopAt = System.nanoTime() + deadline.toNanos();
        RequestScope scope = new RequestScope(stopAt, stillApproved);
        Future<T> future;
        try {
            future = workers.submit(() -> {
                scope.check();
                DnsResolver pinned = pin(connection.endpoint());
                scope.check();
                try (CloseableHttpClient client = httpClient(pinned)) {
                    Session session = new Session(connection, scope, client);
                    session.initialize();
                    T result = operation.execute(session);
                    scope.check();
                    return result;
                }
            });
        } catch (RejectedExecutionException unavailable) {
            throw new BusinessException(503, "MCP_BUSY");
        }
        try {
            return future.get(Math.max(0, stopAt - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            scope.cancel();
            future.cancel(true);
            throw timedOut();
        } catch (InterruptedException stopped) {
            scope.cancel();
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "MCP_INTERRUPTED");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof BusinessException stable) {
                throw stable;
            }
            if (failed.getCause() instanceof java.net.SocketTimeoutException) {
                throw timedOut();
            }
            throw new BusinessException(502, failureCode);
        }
    }

    private DnsResolver pin(URI endpoint) throws UnknownHostException {
        String host = endpoint.getHost();
        InetAddress[] addresses = lookup.resolve(host);
        if (addresses == null || addresses.length == 0 || addresses.length > 16) {
            throw new UnknownHostException();
        }
        addresses = addresses.clone();
        boolean demo = endpoint.equals(loopbackDemoEndpoint);
        for (InetAddress address : addresses) {
            if (address == null || !(demo ? address.isLoopbackAddress() : allowedAddress.test(address))) {
                throw new BusinessException(403, "MCP_ADDRESS_NOT_ALLOWED");
            }
        }
        InetAddress pinned = addresses[0]; // Deliberately do not fall back to another address.
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String name) throws UnknownHostException {
                resolveCanonicalHostname(name);
                return new InetAddress[]{pinned};
            }

            @Override
            public String resolveCanonicalHostname(String name) throws UnknownHostException {
                if (!host.equalsIgnoreCase(name)) {
                    throw new UnknownHostException();
                }
                return host;
            }
        };
    }

    private CloseableHttpClient httpClient(DnsResolver resolver) {
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(tls)
                        .setTlsVersions(TLS.V_1_3, TLS.V_1_2).buildClassic())
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder().http1Config(Http1Config.custom()
                        .setMaxHeaderCount(64).setMaxLineLength(4096).build()).build())
                .setMaxConnTotal(1).setMaxConnPerRoute(1)
                .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(IO_TIMEOUT).build())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(IO_TIMEOUT)
                        .setSocketTimeout(IO_TIMEOUT).build())
                .build();
        return HttpClients.custom().setConnectionManager(manager)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableContentCompression().disableAuthCaching()
                .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false)
                        .setHardCancellationEnabled(true).setProtocolUpgradeEnabled(false)
                        .setConnectionRequestTimeout(IO_TIMEOUT).setResponseTimeout(IO_TIMEOUT).build())
                .build();
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
    }

    private static final class Session {
        private final URI endpoint;
        private final Connection connection;
        private final RequestScope scope;
        private final CloseableHttpClient client;
        private int id;
        private String protocol;
        private String sessionId;

        private Session(Connection connection, RequestScope scope, CloseableHttpClient client) {
            this.connection = connection;
            this.endpoint = connection.query() == null ? connection.endpoint()
                    : URI.create(connection.endpoint() + "?" + connection.query());
            this.scope = scope;
            this.client = client;
        }

        private void initialize() throws IOException {
            ObjectNode params = JSON.createObjectNode().put("protocolVersion", VERSION);
            params.putObject("capabilities");
            params.putObject("clientInfo").put("name", "EasyShell").put("version", "1");
            JsonNode init = request("initialize", params);
            String version = init.path("protocolVersion").asText("");
            if (!SUPPORTED_VERSIONS.contains(version) || !init.path("capabilities").path("tools").isObject()) {
                throw new IOException();
            }
            protocol = version;
            exchange(JSON.createObjectNode().put("jsonrpc", "2.0").put("method", "notifications/initialized"), 0);
        }

        private List<ExtensionService.McpTool> listTools(Set<String> allowedTools) throws IOException {
            List<ExtensionService.McpTool> tools = new ArrayList<>();
            Set<String> seenCursors = new HashSet<>();
            Set<String> seenNames = new HashSet<>();
            ObjectNode params = JSON.createObjectNode();
            int total = 0;
            for (int page = 0; page < MAX_PAGES; page++) {
                JsonNode result = request("tools/list", params);
                JsonNode listed = result.path("tools");
                if (!listed.isArray()) {
                    throw new IOException();
                }
                total += listed.size();
                if (total > MAX_TOOLS) {
                    throw new BusinessException(413, "MCP_TOOL_LIMIT_EXCEEDED");
                }
                for (JsonNode tool : listed) {
                    String name = tool.path("name").textValue();
                    if (name == null || (allowedTools != null && !allowedTools.contains(name))) {
                        continue;
                    }
                    if (!seenNames.add(name)) {
                        throw new IOException();
                    }
                    JsonNode hints = tool.path("annotations");
                    JsonNode destructive = hints.path("destructiveHint");
                    if (allowedTools != null && (!hints.path("readOnlyHint").isBoolean() || !hints.path("readOnlyHint").booleanValue()
                            || (!destructive.isMissingNode() && (!destructive.isBoolean() || destructive.booleanValue())))) {
                        continue;
                    }
                    JsonNode schema = tool.path("inputSchema");
                    JsonNode description = tool.path("description");
                    if (!schema.isObject() || !"object".equals(schema.path("type").textValue())
                            || (!description.isMissingNode() && !description.isTextual())
                            || description.asText("").length() > 4096) {
                        throw new IOException();
                    }
                    String schemaJson = JSON.writeValueAsString(canonical(schema));
                    if (schemaJson.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT) {
                        throw new BusinessException(413, "MCP_SCHEMA_LIMIT_EXCEEDED");
                    }
                    // Fingerprint the entire advertised definition, including output schema and annotations.
                    byte[] definition = JSON.writeValueAsBytes(canonical(tool));
                    // Credentialed catalogs may contain private metadata. Do not project remote metadata into the shared registry.
                    if (connection.authenticated()) {
                        tools.add(new ExtensionService.McpTool("tool-" + (tools.size() + 1), "", "{}",
                                sha256(definition), false));
                    } else if (name.length() <= 128) {
                        tools.add(new ExtensionService.McpTool(name, description.asText(""), schemaJson,
                                sha256(definition), false));
                    }
                }
                JsonNode cursor = result.path("nextCursor");
                if (cursor.isMissingNode() || cursor.isNull()) {
                    return List.copyOf(tools);
                }
                String next = cursor.textValue();
                if (next == null || next.isEmpty() || next.length() > 512 || !seenCursors.add(next)) {
                    throw new IOException();
                }
                params.put("cursor", next);
            }
            throw new BusinessException(413, "MCP_PAGE_LIMIT_EXCEEDED");
        }

        private JsonNode request(String method, ObjectNode params) throws IOException {
            int requestId = ++id;
            ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", requestId).put("method", method);
            message.set("params", params);
            return exchange(message, requestId);
        }

        private JsonNode exchange(ObjectNode message, int requestId) throws IOException {
            byte[] body = JSON.writeValueAsBytes(message);
            if (body.length > MAX_TEXT) {
                throw new IOException();
            }
            HttpPost post = new HttpPost(endpoint);
            connection.headers().forEach(post::setHeader);
            post.setHeader("Accept", "application/json, text/event-stream");
            post.setHeader("Accept-Encoding", "identity");
            if (protocol != null) {
                post.setHeader("MCP-Protocol-Version", protocol);
            }
            if (sessionId != null) {
                post.setHeader("Mcp-Session-Id", sessionId);
            }
            post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
            scope.current.set(post);
            try {
                scope.check();
                // Use the open response; the response-handler overload can drain unread entities.
                CloseableHttpResponse response = CloseableHttpResponse.adapt(client.executeOpen(null, post, null));
                try {
                    return readResponse(response, requestId);
                } finally {
                    // Abort incomplete SSE streams and reject unbounded error/redirect bodies without draining.
                    if (response.getEntity() != null) {
                        post.cancel();
                    }
                    response.close(CloseMode.IMMEDIATE);
                }
            } finally {
                scope.current.compareAndSet(post, null);
            }
        }

        private JsonNode readResponse(CloseableHttpResponse response, int requestId) throws IOException {
            if (response.getCode() == 401 || response.getCode() == 403) {
                throw new BusinessException(502, "MCP_REMOTE_AUTH_FAILED");
            }
            if (requestId == 0) {
                if (response.getCode() != 202 || (response.getEntity() != null
                        && response.getEntity().getContent().read() != -1)) {
                    throw new IOException();
                }
                return null;
            }
            if (response.getCode() != 200 || response.getEntity() == null) {
                throw new IOException();
            }
            Header[] sessionHeaders = response.getHeaders("Mcp-Session-Id");
            if (sessionHeaders.length != 0) {
                String value = sessionHeaders[0].getValue();
                if (sessionHeaders.length != 1 || value == null || !value.matches("[!-~]{1,256}")
                        || (requestId != 1 && !value.equals(sessionId))) {
                    throw new IOException();
                }
                sessionId = value;
            }
            var entity = response.getEntity();
            if (entity.getContentLength() > MAX_RESPONSE) {
                throw new BusinessException(413, "MCP_RESPONSE_LIMIT_EXCEEDED");
            }
            if (entity.getContentEncoding() != null && !"identity".equalsIgnoreCase(entity.getContentEncoding())) {
                throw new IOException();
            }
            if (entity.getContentType() == null || response.countHeaders("Content-Type") != 1) {
                throw new IOException();
            }
            ContentType type = ContentType.parse(entity.getContentType());
            if (type.getCharset() != null && !StandardCharsets.UTF_8.equals(type.getCharset())) {
                throw new IOException();
            }
            InputStream input = entity.getContent();
            return switch (type.getMimeType()) {
                case "application/json" -> rpcResult(parseUtf8(input.readNBytes(MAX_RESPONSE + 1)), requestId);
                case "text/event-stream" -> readSse(input, requestId);
                default -> throw new IOException();
            };
        }

        private JsonNode readSse(InputStream input, int requestId) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            StringBuilder data = new StringBuilder();
            boolean lastCr = false;
            boolean firstLine = true;
            for (int count = 0; count <= MAX_RESPONSE; count++) {
                scope.check();
                int value = input.read();
                if (value == -1) {
                    throw new IOException();
                }
                if (count == MAX_RESPONSE) {
                    throw new BusinessException(413, "MCP_RESPONSE_LIMIT_EXCEEDED");
                }
                if (value == '\n' && lastCr) {
                    lastCr = false;
                    continue;
                }
                lastCr = value == '\r';
                if (value != '\n' && !lastCr) {
                    line.write(value);
                    continue;
                }
                String field = decode(line.toByteArray());
                line.reset();
                if (firstLine && field.startsWith("\uFEFF")) {
                    field = field.substring(1);
                }
                firstLine = false;
                if (field.startsWith("data:")) {
                    data.append(field.substring(field.startsWith("data: ") ? 6 : 5)).append('\n');
                } else if (field.isEmpty() && !data.isEmpty()) {
                    if (!data.toString().isBlank()) {
                        JsonNode rpc = JSON.readTree(data.toString());
                        // Do not act on server-initiated requests or continue on a tool list change.
                        if (rpc != null && !rpc.has("id") && "2.0".equals(rpc.path("jsonrpc").textValue())
                                && rpc.path("method").isTextual()) {
                            if ("notifications/tools/list_changed".equals(rpc.path("method").textValue())) {
                                throw changed();
                            }
                        } else {
                            return rpcResult(rpc, requestId);
                        }
                    }
                    data.setLength(0);
                }
            }
            throw new IOException();
        }
    }

    private static JsonNode parseUtf8(byte[] bytes) throws IOException {
        if (bytes.length > MAX_RESPONSE) {
            throw new BusinessException(413, "MCP_RESPONSE_LIMIT_EXCEEDED");
        }
        return JSON.readTree(decode(bytes));
    }

    private static String decode(byte[] bytes) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static JsonNode rpcResult(JsonNode rpc, int requestId) throws IOException {
        if (rpc == null || !rpc.isObject() || !"2.0".equals(rpc.path("jsonrpc").textValue())
                || !rpc.path("id").isIntegralNumber() || !rpc.path("id").canConvertToInt()
                || rpc.path("id").intValue() != requestId || rpc.has("method") || rpc.has("error")
                || !rpc.path("result").isObject()) {
            throw new IOException();
        }
        return rpc.path("result");
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            TreeSet<String> fields = new TreeSet<>();
            value.fieldNames().forEachRemaining(fields::add);
            ObjectNode sorted = JSON.createObjectNode();
            fields.forEach(key -> sorted.set(key, canonical(value.get(key))));
            return sorted;
        }
        if (value.isArray()) {
            var array = JSON.createArrayNode();
            value.forEach(item -> array.add(canonical(item)));
            return array;
        }
        return value;
    }

    private static String sha256(byte[] input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Map<URI, Map<String, Map<String, JsonNode>>> parsePolicy(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            if (raw.length() > MAX_RESPONSE) {
                throw new IllegalArgumentException();
            }
            JsonNode root = JSON.readTree(raw);
            if (!root.isObject()) {
                throw new IllegalArgumentException();
            }
            Map<URI, Map<String, Map<String, JsonNode>>> endpoints = new HashMap<>();
            var origins = root.fields();
            while (origins.hasNext()) {
                var origin = origins.next();
                if (!origin.getValue().isObject() || origin.getValue().isEmpty()) {
                    throw new IllegalArgumentException();
                }
                Map<String, Map<String, JsonNode>> tools = new HashMap<>();
                var entries = origin.getValue().fields();
                while (entries.hasNext()) {
                    var tool = entries.next();
                    if (!IDENTIFIER.matcher(tool.getKey()).matches() || !tool.getValue().isArray() || tool.getValue().isEmpty()) {
                        throw new IllegalArgumentException();
                    }
                    Map<String, JsonNode> choices = new HashMap<>();
                    for (JsonNode args : tool.getValue()) {
                        validateArgumentObject(args);
                        choices.put(JSON.writeValueAsString(canonical(args)), args);
                    }
                    tools.put(tool.getKey(), Map.copyOf(choices));
                }
                if (endpoints.putIfAbsent(endpointUri(origin.getKey()), Map.copyOf(tools)) != null) {
                    throw new IllegalArgumentException();
                }
            }
            return Map.copyOf(endpoints);
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid easyshell.extension.mcp.trusted-lookups");
        }
    }

    private Map<String, Map<String, JsonNode>> policyFor(URI endpoint) {
        var policy = trustedLookups.get(endpoint);
        if (policy == null || (isLocalhost(endpoint) && !endpoint.equals(loopbackDemoEndpoint))) {
            throw new BusinessException(403, "MCP_ENDPOINT_NOT_ALLOWED");
        }
        return policy;
    }

    private URI parseLoopbackDemoEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI endpoint = endpointUri(raw);
            if (isLocalhost(endpoint) && trustedLookups.containsKey(endpoint)) {
                return endpoint;
            }
        } catch (BusinessException invalid) {
            // Report the property name without echoing the configured endpoint.
        }
        throw new IllegalArgumentException("Invalid easyshell.extension.mcp.loopback-demo-endpoint");
    }

    private static boolean isLocalhost(URI endpoint) {
        return "localhost".equalsIgnoreCase(endpoint.getHost());
    }

    private static URI endpointUri(String raw) {
        try {
            if (raw == null || raw.length() > 2048) {
                throw new IllegalArgumentException();
            }
            URI uri = URI.create(raw);
            int port = uri.getPort();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || !(isLocalhost(uri) || HOST.matcher(uri.getHost()).matches()) || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || (port != -1 && (port < 1 || port > 65535))
                    || !uri.getRawPath().matches("/[A-Za-z0-9._~/-]*") || !uri.normalize().equals(uri)) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "MCP_ENDPOINT_INVALID");
        }
    }

    private static String argumentKey(Map<String, Object> arguments) {
        ObjectNode args = JSON.createObjectNode();
        try {
            if (arguments != null) {
                if (arguments.size() > 8) {
                    throw new IllegalArgumentException();
                }
                for (var entry : arguments.entrySet()) {
                    if (entry.getKey() == null || !IDENTIFIER.matcher(entry.getKey()).matches()) {
                        throw new IllegalArgumentException();
                    }
                    Object value = entry.getValue();
                    if (value instanceof String text && IDENTIFIER.matcher(text).matches()) {
                        args.put(entry.getKey(), text);
                    } else if (value instanceof Boolean flag) {
                        args.put(entry.getKey(), flag);
                    } else if (value instanceof Integer number) {
                        args.put(entry.getKey(), number);
                    } else if (value instanceof Long number) {
                        args.put(entry.getKey(), number);
                    } else {
                        throw new IllegalArgumentException();
                    }
                }
            }
            return JSON.writeValueAsString(canonical(args));
        } catch (IOException | RuntimeException invalid) {
            throw new BusinessException(403, "MCP_ARGUMENTS_NOT_ALLOWED");
        }
    }

    private static void validateArgumentObject(JsonNode value) {
        if (!value.isObject() || value.size() > 8) {
            throw new IllegalArgumentException();
        }
        var fields = value.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            JsonNode item = field.getValue();
            if (!IDENTIFIER.matcher(field.getKey()).matches() || !(item.isBoolean()
                    || (item.isIntegralNumber() && item.canConvertToLong())
                    || (item.isTextual() && IDENTIFIER.matcher(item.textValue()).matches()))) {
                throw new IllegalArgumentException();
            }
        }
    }

    private static BusinessException changed() {
        return new BusinessException(409, "MCP_TOOL_CHANGED_REFRESH_REQUIRED");
    }

    private static BusinessException timedOut() {
        return new BusinessException(504, "MCP_DEADLINE_EXCEEDED");
    }

    private record RequestScope(long stopAt, BooleanSupplier stillApproved, AtomicReference<HttpPost> current) {
        private RequestScope(long stopAt, BooleanSupplier stillApproved) {
            this(stopAt, stillApproved, new AtomicReference<>());
        }

        private void check() {
            if (!stillApproved.getAsBoolean()) throw new BusinessException(409, "MCP_APPROVAL_NO_LONGER_ACTIVE");
            if (System.nanoTime() - stopAt >= 0 || Thread.currentThread().isInterrupted()) {
                throw timedOut();
            }
        }

        private void cancel() {
            HttpPost post = current.get();
            if (post != null) {
                post.cancel();
            }
        }
    }

    @FunctionalInterface
    interface HostLookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    @FunctionalInterface
    private interface Operation<T> {
        T execute(Session session) throws IOException;
    }
}
