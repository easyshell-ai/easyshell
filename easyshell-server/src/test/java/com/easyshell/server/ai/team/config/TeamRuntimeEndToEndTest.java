package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.credential.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.RuntimeTrustedCatalog;
import com.easyshell.server.ai.team.worker.BoundedTeamWorker;
import com.easyshell.server.config.HostAclStartupBarrier;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Latest Flyway + H2 evidence only: real authentication, admission, snapshots and HTTP transport. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team_runtime_e2e;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.show-sql=false",
        "easyshell.ai.team.enabled=true",
        "easyshell.ai.team.lookup-version=1",
        "easyshell.ai.team.execution.enabled=true",
        "easyshell.ai.team.execution.provider=openai",
        "easyshell.ai.team.execution.model=synthetic-team-protocol-v1",
        "easyshell.ai.team.execution.chat-completions-path=/v1/chat/completions",
        "easyshell.ai.team.execution.counter-models=synthetic-team-protocol-v1",
        "easyshell.ai.team.execution.counter-id=synthetic-protocol-counter-v1",
        "easyshell.ai.team.execution.credential-version=11111111-1111-4111-8111-111111111111",
        "easyshell.ai.team.execution.worker-id=synthetic-e2e-worker",
        "easyshell.ai.team.execution.max-output-tokens=32"
})
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TeamRuntimeEndToEndTest.FixtureConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class TeamRuntimeEndToEndTest {
    private static final String MODEL = "synthetic-team-protocol-v1";
    private static final String KEY = "synthetic-local-provider-key-only";
    private static final String VERSION = "11111111-1111-4111-8111-111111111111";
    private static final Path LOOKUP_KEY = createPrivateLookupKey();
    private static final Stub STUB = new Stub();
    private static volatile String credentialReference;

    @DynamicPropertySource static void runtimeProperties(DynamicPropertyRegistry properties) {
        properties.add("easyshell.ai.team.lookup-key-file", LOOKUP_KEY::toString);
        properties.add("easyshell.ai.team.execution.base-url", STUB::baseUrl);
        // Evaluated by settings only after the committed fixture dependency has finished.
        properties.add("easyshell.ai.team.execution.credential-reference", () -> {
            if (credentialReference == null) throw new IllegalStateException("E2E_FIXTURE_NOT_COMMITTED");
            return credentialReference;
        });
    }

    @MockitoBean StringRedisTemplate redis;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired UserRepository users;
    @Autowired UserRefreshGenerationRepository generations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired BoundedTeamWorker worker;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("teamWorkerLifecycle")
    SmartLifecycle lifecycle;
    @Autowired HostAclStartupBarrier startup;

    @AfterAll static void closeFixtures() throws IOException {
        try {
            STUB.server.stop(0);
        } finally {
            Files.deleteIfExists(LOOKUP_KEY);
            Files.deleteIfExists(LOOKUP_KEY.getParent());
        }
    }

    private static Path createPrivateLookupKey() {
        try {
            Path directory = Files.createTempDirectory(Path.of("/tmp/opencode"), "team-runtime-e2e-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path file = Files.createFile(directory.resolve("lookup-key"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            // Synthetic test material, raw bytes as required by TeamDigests; no deployed secret is read.
            Files.write(file, "synthetic-team-e2e-lookup-key-v1-only".getBytes(StandardCharsets.UTF_8));
            return file;
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void realSendSnapshotWorkerAndTrustedResultWithReplay(boolean unknownUsage) throws Exception {
        assertThat(startup.isOpen()).isTrue();
        assertThat(lifecycle).isInstanceOf(ManualWorkerLifecycle.class);
        assertThat(lifecycle.isAutoStartup()).isFalse();
        assertThat(lifecycle.isRunning()).isFalse();
        String token = new TransactionTemplate(transactions).execute(status -> {
            User user = new User();
            user.setUsername("team-e2e-" + UUID.randomUUID());
            user.setPassword("synthetic-not-a-login-password");
            user.setRole("USER");
            user.setStatus(1);
            user = users.saveAndFlush(user);
            long generation = generations.initialize(user.getId());
            assertThat(jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1")).isEqualTo(1);
            return jwt.generateAccessToken(user.getId(), user.getUsername(), generation);
        });
        mvc.perform(get("/api/v1/ai/team/sessions/missing")).andExpect(status().isUnauthorized());
        String root = "/api/v1/ai/team";
        JsonNode created = request(post(root + "/sessions").header("Idempotency-Key", UUID.randomUUID().toString())
                .content("{\"title\":\"Synthetic protocol test\",\"mode\":\"GROUP\"}"), token);
        assertThat(created.path("status").asText()).isEqualTo("APPLIED");
        String session = created.at("/result/sessionId").asText();
        String topic = created.at("/result/topicId").asText();
        String path = root + "/sessions/" + session;
        JsonNode detail = request(get(path), token);
        assertThat(detail.path("mode").asText()).isEqualTo("GROUP");
        assertThat(detail.at("/qualification/conversationAvailable").asBoolean()).isTrue();
        assertThat(detail.at("/qualification/executionAvailable").asBoolean()).isFalse();
        String topicRevision = request(get(path + "/topics"), token).get(0).path("revision").asText();
        String key = UUID.randomUUID().toString();
        String body = json.writeValueAsString(java.util.Map.of("topicId", topic, "content", "Synthetic question",
                "expectedTopicRevision", topicRevision));
        STUB.unknownUsage = unknownUsage;
        int before = STUB.requests.size();
        JsonNode sent = request(post(path + "/messages").header("Idempotency-Key", key).content(body), token);
        assertThat(sent.path("status").asText()).isEqualTo("APPLIED");
        assertThat(sent.at("/result/workItemIds").size()).isEqualTo(1);
        String work = sent.at("/result/workItemIds/0").asText();
        String source = sent.at("/result/messageId").asText();
        assertThat(number("SELECT count(*) FROM ai_chat_message WHERE session_id=? AND sender_kind='USER' AND provenance_type='USER_SUBMISSION'", session)).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_model_input WHERE work_item_id=? AND source_message_id=?", work, Long.parseLong(source))).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_call WHERE work_item_id=?", work)).isZero();
        assertThat(STUB.requests).hasSize(before);
        JsonNode snapshot = json.readTree(jdbc.queryForObject("SELECT config_json FROM ai_team_model_input WHERE work_item_id=?", String.class, work));
        assertThat(snapshot.path("model").asText()).isEqualTo(MODEL);
        assertThat(snapshot.at("/credential/opaqueReference").asText()).isEqualTo(credentialReference);
        assertThat(snapshot.at("/credential/version").asText()).isEqualTo(VERSION);
        assertSafe(snapshot.toString());
        assertSafe(jdbc.queryForObject("SELECT input_json FROM ai_team_model_input WHERE work_item_id=?", String.class, work));
        assertSameReception(request(post(path + "/messages").header("Idempotency-Key", key).content(body), token), sent);
        assertThat(number("SELECT count(*) FROM ai_team_work_item WHERE session_id=?", session)).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_model_input WHERE work_item_id=?", work)).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_call WHERE work_item_id=?", work)).isZero();
        assertThat(number("SELECT count(*) FROM ai_chat_message WHERE session_id=? AND provenance_type='USER_SUBMISSION'", session)).isEqualTo(1);
        assertThat(STUB.requests).hasSize(before);
        assertThat(worker.executionTick()).isEqualTo(BoundedTeamWorker.TickResult.PROCESSED);
        assertThat(STUB.requests).hasSize(before + 1);
        Captured captured = STUB.requests.get(before);
        assertThat(captured.method()).isEqualTo("POST");
        assertThat(captured.authorization()).isEqualTo("Bearer " + KEY);
        JsonNode payload = json.readTree(captured.body());
        assertThat(payload.path("model").asText()).isEqualTo(MODEL);
        assertThat(payload.path("stream").asBoolean()).isTrue();
        assertThat(payload.path("messages").size()).isEqualTo(2);
        assertThat(payload.at("/messages/0/role").asText()).isEqualTo("system");
        assertThat(payload.at("/messages/1/content").asText()).isEqualTo("Synthetic question");
        assertThat(payload.path("tools").size()).isZero();
        assertSafe(captured.body());

        JsonNode workStatus = request(get(path + "/work-items/" + work), token);
        assertThat(workStatus.path("state").asText()).isEqualTo("FINISHED");
        assertThat(workStatus.path("outcome").asText()).isEqualTo("COMPLETED");
        String run = workStatus.path("activeRunId").asText();
        String call = jdbc.queryForObject("SELECT id FROM ai_team_call WHERE work_item_id=?", String.class, work);
        JsonNode callStatus = request(get(path + "/work-items/" + work + "/runs/" + run + "/calls/" + call), token);
        assertThat(callStatus.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(callStatus.path("usageStatus").asText()).isEqualTo(unknownUsage ? "UNKNOWN" : "REPORTED");
        assertThat(callStatus.path("settlementState").asText()).isEqualTo(unknownUsage ? "RESERVED" : "SETTLED");
        assertThat(callStatus.path("settledTokens").asLong()).isEqualTo(unknownUsage ? 0 : 12);
        assertThat(number("SELECT count(*) FROM ai_team_call c JOIN ai_team_model_input i ON c.model_input_id=i.id WHERE c.id=? AND i.work_item_id=? AND c.request_digest=i.input_digest", call, work)).isEqualTo(1);
        assertThat(workStatus.path("consumedTokens").asLong()).isEqualTo(unknownUsage ? 0 : 12);
        long reserved = workStatus.path("reservedTokens").asLong();
        if (unknownUsage) assertThat(reserved).isPositive();
        else assertThat(reserved).isZero();
        JsonNode history = request(get(path + "/messages"), token);
        List<JsonNode> results = new java.util.ArrayList<>();
        history.path("items").forEach(m -> { if (m.path("kind").asText().equals("RESULT")) results.add(m); });
        assertThat(results).hasSize(1);
        JsonNode answer = results.get(0);
        assertThat(answer.path("content").asText()).isEqualTo("Synthetic answer");
        assertThat(answer.at("/sender/kind").asText()).isEqualTo("AGENT");
        assertThat(answer.at("/sender/agentIdentityId").asText()).isEqualTo("professional-coordinator-model-only-v1");
        assertThat(answer.at("/sender/participantId").asText()).isEqualTo(detail.path("coordinatorParticipantId").asText());
        assertThat(answer.at("/provenance/type").asText()).isEqualTo("AGENT_RUN");
        assertThat(answer.at("/provenance/workItemId").asText()).isEqualTo(work);
        assertThat(answer.at("/provenance/runId").asText()).isEqualTo(run);
        assertThat(answer.at("/provenance/callId").asText()).isEqualTo(call);
        assertThat(number("SELECT count(*) FROM ai_chat_message WHERE call_id=? AND sender_user_id IS NULL AND sender_producer IS NULL AND provenance_type='AGENT_RUN'", call)).isEqualTo(1);
        JsonNode events = request(get(path + "/events"), token);
        List<String> types = new java.util.ArrayList<>();
        events.path("items").forEach(e -> types.add(e.path("type").asText()));
        assertThat(types).contains("message.created", "reception.changed", "work_item.changed", "run.changed", "call.changed");
        assertSameReception(request(post(path + "/messages").header("Idempotency-Key", key).content(body), token), sent);
        assertThat(worker.executionTick()).isEqualTo(BoundedTeamWorker.TickResult.IDLE);
        assertThat(STUB.requests).hasSize(before + 1);
        assertThat(number("SELECT count(*) FROM ai_team_work_item WHERE session_id=?", session)).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_call WHERE work_item_id=?", work)).isEqualTo(1);
        assertThat(number("SELECT count(*) FROM ai_team_model_input WHERE work_item_id=?", work)).isEqualTo(1);
        for (JsonNode publicView : List.of(detail, sent, workStatus, callStatus, history, events)) {
            assertSafe(publicView.toString());
            assertThat(publicView.toString()).doesNotContain(credentialReference, VERSION, "configJson", "inputJson");
        }
    }

    private static void assertSameReception(JsonNode replay, JsonNode original) {
        for (String field : List.of("receptionOperationId", "sessionId", "requesterUserId", "operationType",
                "status", "result", "error")) {
            assertThat(replay.path(field)).as("replayed reception %s", field).isEqualTo(original.path(field));
        }
        for (String field : List.of("createdAt", "updatedAt", "idempotencyExpiresAt")) {
            assertThat(original.path(field).isTextual()).as("original %s present", field).isTrue();
            assertThat(replay.path(field).isTextual()).as("replayed %s present", field).isTrue();
            // H2 TIMESTAMP(6) rounds rather than truncates the original nanosecond Instant.
            Instant expected = Instant.parse(original.path(field).asText()).plusNanos(500).truncatedTo(ChronoUnit.MICROS);
            assertThat(Instant.parse(replay.path(field).asText())).as("replayed %s at database precision", field)
                    .isEqualTo(expected);
        }
        var originalFields = new java.util.HashSet<String>();
        var replayFields = new java.util.HashSet<String>();
        original.fieldNames().forEachRemaining(originalFields::add);
        replay.fieldNames().forEachRemaining(replayFields::add);
        assertThat(replayFields).isEqualTo(originalFields);
    }

    private long number(String sql, Object... arguments) { return jdbc.queryForObject(sql, Long.class, arguments); }
    private static void assertSafe(String text) { assertThat(text).doesNotContain(KEY, "ciphertext", "api-key"); }
    private JsonNode request(MockHttpServletRequestBuilder request, String token) throws Exception {
        String response = mvc.perform(request.header("Authorization", "Bearer " + token).contentType("application/json"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode envelope = json.readTree(response);
        assertThat(envelope.path("code").asInt()).isEqualTo(200);
        return envelope.path("data");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixtureConfiguration {
        @Bean static BeanPostProcessor manualWorkerLifecycle(ConfigurableListableBeanFactory factory) {
            return new DestructionAwareBeanPostProcessor() {
                private ManualWorkerLifecycle manual;

                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!"teamWorkerLifecycle".equals(name)) return bean;
                    if (!(bean instanceof TeamWorkerLifecycle real)) {
                        throw new IllegalStateException("E2E_REAL_LIFECYCLE_REQUIRED");
                    }
                    // Resolve only after the real lifecycle has been constructed with its real dependencies.
                    manual = new ManualWorkerLifecycle(real, factory.getBean(BoundedTeamWorker.class),
                            factory.getBean(TeamCancellationExecutor.class), factory.getBean(TeamRuntimeSettings.class));
                    return manual;
                }

                @Override public boolean requiresDestruction(Object bean) {
                    return bean instanceof TeamWorkerLifecycle || bean instanceof ManualWorkerLifecycle;
                }

                @Override public void postProcessBeforeDestruction(Object bean, String name) {
                    // Spring may retain the original bean for destruction, rather than its exposed wrapper.
                    if ("teamWorkerLifecycle".equals(name) && manual != null) manual.destroy();
                }
            };
        }

        @Bean static BeanFactoryPostProcessor seedBeforeSettings() {
            return factory -> factory.getBeanDefinition("teamRuntimeSettings")
                    .setDependsOn("teamRuntimeE2eCredentialFixture");
        }

        @Bean String teamRuntimeE2eCredentialFixture(AiTeamCredentialWriter writer,
                AiTeamCredentialRepository metadata, PlatformTransactionManager transactions) {
            String reference = new TransactionTemplate(transactions).execute(status -> {
                // Real Flyway Java migration must already have seeded this immutable reference.
                var migrated = metadata.findById(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
                assertThat(migrated.getCredentialVersion()).isNull();
                writer.writeOpenAiKey(KEY);
                var saved = metadata.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
                assertThat(saved.getCredentialVersion()).isNotBlank();
                saved.setCredentialVersion(VERSION);
                metadata.saveAndFlush(saved); // Explicit resave: no detached-entity/dirty-checking assumption.
                return saved.getCredentialRef();
            });
            credentialReference = reference; // Publish only after commit.
            return reference;
        }

        @Bean RuntimeTrustedCatalog.TokenCounter syntheticProtocolCounter() {
            return new RuntimeTrustedCatalog.TokenCounter() {
                public String id() { return "synthetic-protocol-counter-v1"; }
                public long upperBound(FixedModelConfiguration c, String system, List<TeamModelAdapter.Turn> turns) {
                    // Test-only synthetic protocol: one unit per UTF-8 byte plus explicit role/frame overhead.
                    if (!MODEL.equals(c.model()) || !"openai".equals(c.provider())
                            || !STUB.baseUrl().equals(c.baseUrl()) || !"/v1/chat/completions".equals(c.chatCompletionsPath())) {
                        throw new IllegalArgumentException("UNSUPPORTED_SYNTHETIC_PROTOCOL");
                    }
                    long count = 32L + system.getBytes(StandardCharsets.UTF_8).length;
                    for (var turn : turns) count += 16L + turn.text().getBytes(StandardCharsets.UTF_8).length;
                    return count;
                }
            };
        }
    }

    /** Only this bean is wrapped. No execution/maintenance scheduler is ever started in this test. */
    static final class ManualWorkerLifecycle implements SmartLifecycle, DisposableBean {
        private final TeamWorkerLifecycle real;
        private final BoundedTeamWorker worker;
        private final TeamCancellationExecutor cancellations;
        private final TeamRuntimeSettings settings;
        private boolean stopped;

        ManualWorkerLifecycle(TeamWorkerLifecycle real, BoundedTeamWorker worker,
                TeamCancellationExecutor cancellations, TeamRuntimeSettings settings) {
            this.real = real;
            this.worker = worker;
            this.cancellations = cancellations;
            this.settings = settings;
        }

        @Override public boolean isAutoStartup() { return false; }
        @Override public boolean isRunning() { return false; }
        @Override public int getPhase() { return real.getPhase(); }
        @Override public void start() { throw new IllegalStateException("E2E_MANUAL_TICKS_ONLY"); }
        @Override public synchronized void stop() {
            if (stopped) return;
            stopped = true;
            try {
                worker.requestStop();
                real.stop(); // Never started: the real lifecycle owns no scheduler threads.
            } finally {
                // Real stop() returns early when not running, so explicitly clean its cancellation lane.
                cancellations.shutdown();
                cancellations.await(System.nanoTime() + settings.shutdownWait().toNanos());
            }
        }
        @Override public void stop(Runnable callback) { try { stop(); } finally { callback.run(); } }
        @Override public void destroy() { stop(); }
    }

    record Captured(String method, String authorization, String body) {}
    static final class Stub {
        final HttpServer server;
        final List<Captured> requests = new CopyOnWriteArrayList<>();
        volatile boolean unknownUsage;
        Stub() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/v1/chat/completions", exchange -> {
                    try (exchange) {
                        requests.add(new Captured(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Authorization"),
                                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                        String chunk = "{\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                                + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Synthetic answer\"},\"finish_reason\":null}]}";
                        String finish = "{\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                                + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]"
                                + (unknownUsage ? "}" : ",\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":5,\"total_tokens\":12}}" );
                        byte[] bytes = ("data: " + chunk + "\n\ndata: " + finish + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                });
                server.start();
            } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
        }
        String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    }
}
