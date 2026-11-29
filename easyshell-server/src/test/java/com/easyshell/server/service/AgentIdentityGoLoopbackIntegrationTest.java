package com.easyshell.server.service;

import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.SetupStateRepository;
import com.easyshell.server.config.HostAclStartupBarrier;
import com.easyshell.server.security.AgentCredentialGenerationValidator;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real HTTP + real Java primitives + real Go client. H2 evidence, not MySQL lock evidence. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "server.forward-headers-strategy=none", "spring.jpa.show-sql=false",
        "logging.level.org.hibernate.SQL=OFF", "logging.level.org.hibernate.orm.jdbc.bind=OFF"})
@ActiveProfiles("test")
class AgentIdentityGoLoopbackIntegrationTest {
    private static final int IDENTITY_PORT = freeLoopbackPort();

    private static int freeLoopbackPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (Exception e) { throw new IllegalStateException("Cannot reserve loopback test port", e); }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        String url = "jdbc:h2:mem:go_bound_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
        properties.add("spring.datasource.url", () -> url);
        properties.add("easyshell.agent.identity.enrollment-loopback-enabled", () -> true);
        properties.add("easyshell.agent.identity.enrollment-loopback-port", () -> IDENTITY_PORT);
    }

    @LocalServerPort int port;
    @TempDir Path privateDirectory;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AgentRepository agents;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder passwords;
    @Autowired JwtUtils jwt;
    @Autowired AgentCredentialGenerationValidator validator;
    @Autowired SetupStateRepository setupState;
    @Autowired HostAclStartupBarrier startupBarrier;
    @Autowired PlatformTransactionManager transactions;
    // Redis refresh storage is unrelated to BOUND identity. All identity/audit/JWT/DB beans are real.
    @MockitoBean StringRedisTemplate redis;

    @Test
    void realGoClientBindsProvesRenewsAcrossProcessRestartAndRejectsDowngrades() throws Exception {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Files.setPosixFilePermissions(privateDirectory, PosixFilePermissions.fromString("rwx------"));
        String agentId = "go-bound-" + UUID.randomUUID();
        Agent agent = new Agent(); agent.setId(agentId); agent.setHostname("before-proof"); agent.setIp("192.0.2.1");
        agents.saveAndFlush(agent);
        jdbc.update("INSERT INTO host_identity (agent_id, generation, active) VALUES (?, 7, 1)", agentId);
        String password = UUID.randomUUID().toString();
        User user = new User(); user.setUsername("go-human-" + UUID.randomUUID());
        user.setPassword(passwords.encode(password)); user.setStatus(1); users.saveAndFlush(user);
        jdbc.update("INSERT INTO user_refresh_generation (user_id, generation) VALUES (?, 0)", user.getId());
        // The fresh DB starts without users, so startup correctly leaves setup pending.
        // This fixture creates the first human after startup; complete its ledger using
        // the real transactional primitive rather than bypassing the startup filter.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            if (!setupState.lock()) setupState.complete();
        });
        assertTrue(startupBarrier.isOpen(), "real startup migration must open the request barrier");
        assertTrue(setupState.isInitialized(), "human fixture must complete setup before enrollment");

        JsonNode login = post("/api/v1/auth/login", Map.of("username", user.getUsername(), "password", password), null);
        String access = login.path("accessToken").asText();
        assertFalse(access.isBlank(), "real human login must issue access token");
        JsonNode enrollment = post("/api/v1/hosts/" + agentId + "/identity/enrollment",
                Map.of("generation", 7, "confirm", true), access);
        String secret = enrollment.path("enrollmentToken").asText();
        assertTrue(secret.matches("[A-Za-z0-9_-]{43}"), "enrollment must return one-time secret");
        Path tokenFile = privateFile("enrollment", secret);
        Path legacyFile = privateFile("legacy", jwt.generateAgentToken(agentId));
        Path identityDir = privateDirectory.resolve("identity");
        Path fixture = privateFile("fixture.json", "");
        for (String phase : new String[]{"enroll", "restart"}) {
            Files.writeString(fixture, json.writeValueAsString(Map.of("server", "http://127.0.0.1:" + IDENTITY_PORT, "apiServer", origin(), "agentId", agentId,
                    "generation", 7, "dir", identityDir.toString(), "enrollmentFile", tokenFile.toString(),
                    "legacyFile", legacyFile.toString(), "phase", phase)));
            runGo(fixture);
            String credential = Files.readString(identityDir.resolve("issued.jwt"));
            // Parse verifies actual HMAC signature/expiry, unlike merely decoding the Go-side JWT.
            assertTrue(jwt.validateToken(credential), "Java must verify issued JWT signature");
            var claims = jwt.parseToken(credential);
            assertEquals("bound-agent", claims.get("type"));
            assertEquals(agentId, claims.getSubject());
            assertEquals(7L, ((Number) claims.get("host_generation")).longValue());
            assertTrue(validator.validate(credential).isPresent());
            assertFalse(validator.permitsLegacy(agentId));
            // The Agent removes the one-time enrollment file after a successful bind; tolerate
            // an already-removed file while still ensuring the restart cannot re-enroll.
            if (phase.equals("enroll")) Files.deleteIfExists(tokenFile);
        }
        Agent updated = agents.findById(agentId).orElseThrow();
        assertEquals("go-loopback-host", updated.getHostname());
        assertEquals("192.0.2.73", updated.getReportedIp());
        assertEquals("127.0.0.1", updated.getConnectionIp());
        assertEquals("agent_report", updated.getIpSource());
        assertEquals("bound-integration", updated.getAgentVersion());
        assertEquals(12.5, updated.getCpuUsage());
        assertEquals(23.5, updated.getMemUsage());
        assertEquals(34.5, updated.getDiskUsage());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_bound_key WHERE agent_id = ?", Integer.class, agentId));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM agent_enrollment_token WHERE agent_id = ? AND consumed_at IS NOT NULL", Integer.class, agentId));
    }

    private String origin() { return "http://127.0.0.1:" + port; }

    private Path privateFile(String name, String content) throws Exception {
        Path file = Files.createFile(privateDirectory.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, content);
        return file;
    }

    private JsonNode post(String path, Object body, String bearer) throws Exception {
        String server = path.contains("/identity/") ? "http://127.0.0.1:" + IDENTITY_PORT : origin();
        var request = HttpRequest.newBuilder(URI.create(server + path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json");
        if (bearer != null) request.header("Authorization", "Bearer " + bearer);
        var response = HttpClient.newHttpClient().send(request.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "real API HTTP status");
        assertEquals("no-store", path.contains("/identity/") ? response.headers().firstValue("Cache-Control").orElse("") : "no-store");
        JsonNode envelope = json.readTree(response.body());
        assertEquals(200, envelope.path("code").asInt(), "real API envelope status");
        return envelope.path("data");
    }

    private void runGo(Path fixture) throws Exception {
        Path module = Path.of(System.getProperty("user.dir")).resolve("../easyshell-agent").normalize();
        assertTrue(Files.isRegularFile(module.resolve("go.mod")), "Go module must be available beside server");
        Path output = privateFile("go-output-" + UUID.randomUUID(), "");
        String go = Files.isExecutable(Path.of("/usr/local/go/bin/go")) ? "/usr/local/go/bin/go" : "go";
        ProcessBuilder builder = new ProcessBuilder(go, "test", "./internal/client", "-run", "^TestJavaLoopbackBoundIntegration$", "-count=1", "-timeout=90s");
        builder.directory(module.toFile());
        builder.environment().put("EASYSHELL_JAVA_BOUND_FIXTURE", fixture.toString());
        builder.environment().put("PATH", "/usr/local/go/bin:" + builder.environment().getOrDefault("PATH", ""));
        builder.redirectErrorStream(true).redirectOutput(output.toFile());
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Go integration subprocess timed out");
            // Diagnostics are fixed-text test failures, but do not expose arbitrary child output.
            String category = "unclassified";
            // Only allowlisted constant diagnostics may escape the private child output.
            String childOutput = Files.readString(output);
            for (String known : new String[]{"bound authenticate: malformed credential",
                    "bound authenticate: invalid credential identity or expiry", "bound authenticate: invalid payload",
                    "bound challenge: invalid payload", "bound challenge: invalid or expired challenge",
                    "bound bind: invalid or rejected response", "bound authenticate: invalid or rejected response"}) {
                if (childOutput.contains("real Java bind/challenge/proof failed: " + known)) { category = known; break; }
            }
            assertEquals(0, process.exitValue(), "Go integration failed: " + category);
        } finally {
            if (process.isAlive()) { process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS); }
        }
    }
}
