package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.credential.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.RuntimeTrustedCatalog;
import com.easyshell.server.ai.team.worker.BoundedTeamWorker;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.*;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Opt-in external inference using explicit actual-usage accounting, without a synthetic token counter. */
@EnabledIfEnvironmentVariable(named = "TEAM_REAL_E2E", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.flyway.user=sa", "spring.flyway.password=",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "easyshell.ai.team.enabled=true", "easyshell.ai.team.execution.enabled=true",
        "easyshell.ai.team.consultation.enabled=true", "easyshell.ai.team.lookup-version=1",
        "easyshell.ai.team.consultation.operations-tokens=12000",
        "easyshell.ai.team.consultation.security-tokens=12000",
        "easyshell.ai.team.consultation.summary-tokens=24000",
        "easyshell.ai.team.execution.provider=openai",
        "easyshell.ai.team.execution.chat-completions-path=/v1/chat/completions",
        "easyshell.ai.team.execution.budget-mode=ACTUAL_USAGE",
        "easyshell.ai.team.execution.credential-version=11111111-1111-4111-8111-111111111111",
        "easyshell.ai.team.execution.worker-id=isolated-real-e2e",
        "easyshell.ai.team.execution.max-output-tokens=4096",
        "easyshell.ai.team.execution.lease-ms=300000",
        "easyshell.ai.team.execution.overall-timeout-ms=120000",
        "easyshell.ai.team.execution.read-timeout-ms=120000"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE, printOnlyOnFailure = false)
@Import(TeamRealProviderEndToEndTest.Fixture.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TeamRealProviderEndToEndTest {
    private static final String VERSION = "11111111-1111-4111-8111-111111111111";
    private static final String DATABASE = "jdbc:h2:mem:team_real_provider_e2e_" + UUID.randomUUID();
    private static final String DATABASE_URL = DATABASE + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private static volatile String reference;
    private static Path lookup;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        // Dynamic properties override deployment environment variables before migrations or JPA run.
        registry.add("spring.datasource.url", () -> DATABASE_URL);
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.flyway.url", () -> DATABASE_URL);
        registry.add("spring.flyway.driver-class-name", () -> "org.h2.Driver");
        registry.add("spring.flyway.user", () -> "sa");
        registry.add("spring.flyway.password", () -> "");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.jpa.show-sql", () -> "false");
        registry.add("spring.mvc.log-request-details", () -> "false");
        registry.add("spring.test.mockmvc.print", () -> "NONE");
        registry.add("spring.test.mockmvc.print-only-on-failure", () -> "false");
        // Provider failures may embed raw HTTP bodies; only explicit category/count diagnostics below are safe.
        for (String logger : List.of("com.easyshell", "org.springframework", "org.hibernate",
                "org.apache.hc", "org.flywaydb", "reactor.netty", "io.netty")) {
            registry.add("logging.level." + logger, () -> "OFF");
        }
        registry.add("easyshell.ai.team.lookup-key-file", () -> lookup().toString());
        registry.add("easyshell.ai.team.execution.base-url", TeamRealProviderEndToEndTest::endpoint);
        registry.add("easyshell.ai.team.execution.model", () -> required("TEAM_REAL_E2E_MODEL"));
        registry.add("easyshell.ai.team.execution.counter-models", () -> required("TEAM_REAL_E2E_MODEL"));
        registry.add("easyshell.ai.team.execution.credential-reference", () -> {
            if (reference == null) throw new IllegalStateException("REAL_E2E_CREDENTIAL_NOT_COMMITTED");
            return reference;
        });
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired UserRepository users;
    @Autowired UserRefreshGenerationRepository generations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired BoundedTeamWorker worker;
    @MockitoBean StringRedisTemplate redis;

    @AfterAll static void cleanup() throws Exception {
        if (lookup != null) { Files.deleteIfExists(lookup); Files.deleteIfExists(lookup.getParent()); }
    }

    @Test void externalInferenceThroughAdmissionWorkerAndLedger() throws Exception {
        String token = new TransactionTemplate(transactions).execute(status -> {
            var user = new User();
            user.setUsername("real-provider-proof-" + UUID.randomUUID());
            user.setPassword("not-a-login-password"); user.setRole("USER"); user.setStatus(1);
            user = users.saveAndFlush(user);
            long generation = generations.initialize(user.getId());
            jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
            return jwt.generateAccessToken(user.getId(), user.getUsername(), generation);
        });
        if (!"CONSULT_ONLY".equals(System.getenv("TEAM_REAL_E2E_MODE"))) {
            scenario(token, "Choose DIRECT. Answer this simple arithmetic question: what is 2 plus 2?", false);
        }
        scenario(token, "Choose CONSULT. Have the resource expert assess capacity and the safety expert assess risks for a hypothetical service rollout, then summarize their advice. No commands or tools are needed.", true);
    }

    private void scenario(String token, String question, boolean consultation) throws Exception {
        JsonNode created = postJson("/api/v1/ai/team/sessions", "{\"title\":\"Isolated inference proof\",\"mode\":\"GROUP\"}", token);
        assertThat(created.path("status").asText()).isEqualTo("APPLIED");
        String session = created.at("/result/sessionId").asText();
        String topic = created.at("/result/topicId").asText();
        String path = "/api/v1/ai/team/sessions/" + session;
        String revision = getJson(path + "/topics", token).get(0).path("revision").asText();
        String body = json.writeValueAsString(Map.of("topicId", topic, "content", question, "expectedTopicRevision", revision));
        JsonNode sent = postJson(path + "/messages", body, token);
        assertThat(sent.path("status").asText()).isEqualTo("APPLIED");
        String root = sent.at("/result/workItemIds/0").asText();
        assertThat(count("select count(*) from ai_team_call where session_id=?", session)).isZero();
        try {
            for (int tick = 0; tick < 8; tick++) {
                worker.maintenanceTick();
                worker.executionTick();
                String state = jdbc.queryForObject("select state from ai_team_work_item where id=?", String.class, root);
                System.out.printf("TEAM_E2E tick=%d state=%s calls=%d%n", tick,
                        safeCategory(state), count("select count(*) from ai_team_call where session_id=?", session));
                if ("FINISHED".equals(state)) break;
            }
        } finally {
            diagnostics(session);
        }
        assertThat(jdbc.queryForObject("select outcome from ai_team_work_item where id=?", String.class, root)).isEqualTo("COMPLETED");
        int models = consultation ? 4 : 1;
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='MODEL' and status='SUCCEEDED'", session)).isEqualTo(models);
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='CONSULTATION' and status='SUCCEEDED'", session)).isEqualTo(consultation ? 2 : 0);
        assertThat(count("select count(*) from ai_team_call where session_id=?", session)).isEqualTo(consultation ? 6 : 1);
        assertThat(count("select count(*) from ai_team_work_item where parent_work_item_id=? and state='FINISHED' and outcome='COMPLETED'", root)).isEqualTo(consultation ? 2 : 0);
        assertThat(count("select count(*) from ai_team_model_input where session_id=? and model_phase='EXPERT'", session)).isEqualTo(consultation ? 2 : 0);
        assertThat(count("select count(*) from ai_team_model_input where session_id=? and model_phase='SUMMARY'", session)).isEqualTo(consultation ? 1 : 0);
        assertThat(count("select count(*) from ai_team_call c join ai_team_model_input i on i.id=c.model_input_id where c.session_id=? and c.call_kind='MODEL' and c.request_digest=i.input_digest and c.work_item_id=i.work_item_id and c.model_phase=i.model_phase", session)).isEqualTo(models);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='RESULT'", session)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_call where session_id=? and retry_of_call_id is not null", session)).isZero();
    }

    private void diagnostics(String session) {
        jdbc.query("select call_kind, model_phase, status, error_reason, usage_status, started_at, finished_at "
                        + "from ai_team_call where session_id=? order by created_at, id", rs -> {
            LocalDateTime start = rs.getObject("started_at", LocalDateTime.class);
            LocalDateTime end = rs.getObject("finished_at", LocalDateTime.class);
            System.out.printf("TEAM_E2E call_kind=%s phase=%s status=%s error_category=%s usage=%s duration_ms=%s%n",
                    safeCategory(rs.getString("call_kind")), safeCategory(rs.getString("model_phase")),
                    safeCategory(rs.getString("status")), safeCategory(rs.getString("error_reason")),
                    safeCategory(rs.getString("usage_status")),
                    start == null || end == null ? "unknown" : Long.toString(Duration.between(start, end).toMillis()));
        }, session);
    }

    private static String safeCategory(String value) {
        return value == null ? "none" : switch (value) {
            case "MODEL", "TOOL", "CONSULTATION", "SINGLE", "PLANNING", "EXPERT", "SUMMARY",
                    "QUEUED", "RUNNING", "FINISHED", "COMPLETED", "SUCCEEDED", "FAILED", "CANCELLED", "UNKNOWN", "REPORTED",
                    "NOT_SENT", "MODEL_OUTCOME_UNKNOWN", "CANCEL_REQUESTED", "DEADLINE_EXCEEDED" -> value;
            default -> "other";
        };
    }

    private long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }
    private JsonNode getJson(String path, String token) throws Exception {
        return requestJson(path, null, token);
    }
    private JsonNode postJson(String path, String body, String token) throws Exception {
        return requestJson(path, body, token);
    }
    private JsonNode requestJson(String path, String body, String token) throws Exception {
        var request = body == null ? get(path) : post(path)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType("application/json").content(body);
        final org.springframework.mock.web.MockHttpServletResponse response;
        try {
            response = mvc.perform(request.header("Authorization", "Bearer " + token)).andReturn().getResponse();
        } catch (Exception failure) {
            // Do not retain the cause: servlet/provider exceptions may contain credentials or response bodies.
            throw new AssertionError("REAL_E2E_HTTP_DISPATCH_FAILED method=" + (body == null ? "GET" : "POST")
                    + " category=" + failure.getClass().getSimpleName());
        }
        assertThat(response.getStatus()).as("REAL_E2E_HTTP_STATUS method=%s", body == null ? "GET" : "POST").isEqualTo(200);
        try {
            return json.readTree(response.getContentAsString()).path("data");
        } catch (Exception failure) {
            throw new AssertionError("REAL_E2E_HTTP_INVALID_JSON");
        }
    }
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("REAL_E2E_CONFIGURATION_MISSING: " + name);
        return value;
    }
    private static String endpoint() {
        String value = required("TEAM_REAL_E2E_BASE_URL");
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null)
                throw new IllegalArgumentException();
            return value;
        } catch (IllegalArgumentException failure) { throw new IllegalStateException("REAL_E2E_HTTPS_ENDPOINT_REQUIRED"); }
    }
    private static synchronized Path lookup() {
        if (lookup != null) return lookup;
        try {
            Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "team-real-e2e-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            lookup = Files.createFile(dir.resolve("lookup"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(lookup, UUID.randomUUID().toString());
            return lookup;
        } catch (Exception failure) { throw new IllegalStateException("REAL_E2E_LOOKUP_FAILED"); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean @Primary TeamModelAdapter diagnosticModelAdapter(DefaultTeamModelAdapter delegate) {
            return (request, run) -> {
                long started = System.nanoTime();
                ModelResult result = delegate.generate(request, run);
                var usage = result.usage();
                System.out.printf("TEAM_E2E model_status=%s usage=%s input_tokens=%s output_tokens=%s total_tokens=%s duration_ms=%d%n",
                        result.status(), usage.known() ? "REPORTED" : "UNKNOWN", usage.promptTokens(),
                        usage.completionTokens(), usage.totalTokens(), Duration.ofNanos(System.nanoTime() - started).toMillis());
                return result;
            };
        }

        @Bean static BeanPostProcessor manualWorkerLifecycle(ConfigurableListableBeanFactory factory) {
            return TeamRuntimeEndToEndTest.FixtureConfiguration.manualWorkerLifecycle(factory);
        }
        @Bean static BeanFactoryPostProcessor seedBeforeSettings() {
            return factory -> factory.getBeanDefinition("teamRuntimeSettings").setDependsOn("realProviderCredentialFixture");
        }
        @Bean String realProviderCredentialFixture(AiTeamCredentialWriter writer, AiTeamCredentialRepository metadata,
                PlatformTransactionManager transactions, javax.sql.DataSource dataSource) {
            String key;
            try {
                try (var connection = dataSource.getConnection()) {
                    if (!DATABASE.equals(connection.getMetaData().getURL()))
                        throw new IllegalStateException();
                }
                Path file = Path.of(required("TEAM_REAL_E2E_KEY_FILE"));
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !Files.getPosixFilePermissions(file).equals(PosixFilePermissions.fromString("rw-------")))
                    throw new IllegalStateException();
                key = Files.readString(file, StandardCharsets.UTF_8).strip();
                if (key.isBlank() || key.contains("\n") || key.contains("\r")) throw new IllegalStateException();
            } catch (Exception failure) { throw new IllegalStateException("REAL_E2E_PRIVATE_KEY_FILE_INVALID"); }
            reference = new TransactionTemplate(transactions).execute(status -> {
                writer.writeOpenAiKey(key);
                var row = metadata.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
                row.setCredentialVersion(VERSION); metadata.saveAndFlush(row); return row.getCredentialRef();
            });
            return reference;
        }
    }
}
