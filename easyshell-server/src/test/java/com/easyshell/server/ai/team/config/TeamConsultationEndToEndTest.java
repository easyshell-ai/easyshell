package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.team.credential.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.*;
import com.easyshell.server.ai.team.execution.*;
import com.easyshell.server.ai.team.service.*;
import com.easyshell.server.ai.team.worker.*;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.*;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.*;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real TeamService admission, Flyway/JPA, JWT and loopback transport; no fixture-written ledger. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team_consultation_e2e;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "easyshell.ai.team.enabled=true", "easyshell.ai.team.execution.enabled=true",
        "easyshell.ai.team.consultation.enabled=true", "easyshell.ai.team.lookup-version=1",
        "easyshell.ai.team.consultation.operations-tokens=12000",
        "easyshell.ai.team.consultation.security-tokens=12000",
        "easyshell.ai.team.consultation.summary-tokens=24000",
        "easyshell.ai.team.execution.provider=openai", "easyshell.ai.team.execution.model=synthetic-consultation-v1",
        "easyshell.ai.team.execution.chat-completions-path=/v1/chat/completions",
        "easyshell.ai.team.execution.counter-models=synthetic-consultation-v1",
        "easyshell.ai.team.execution.counter-id=synthetic-consultation-counter-v1",
        "easyshell.ai.team.execution.credential-version=11111111-1111-4111-8111-111111111111",
        "easyshell.ai.team.execution.worker-id=consultation-e2e", "easyshell.ai.team.execution.max-output-tokens=512"
})
@ActiveProfiles("test") @AutoConfigureMockMvc
@Import(TeamConsultationEndToEndTest.Fixture.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TeamConsultationEndToEndTest {
    static final String KEY = "synthetic-consultation-key", MODEL = "synthetic-consultation-v1";
    static final String VERSION = "11111111-1111-4111-8111-111111111111";
    static final Path LOOKUP = lookup();
    static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    static final HttpServer STUB = stub();
    static volatile String reference;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired UserRepository users;
    @Autowired UserRefreshGenerationRepository generations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired BoundedTeamWorker worker;
    @Autowired org.springframework.context.ApplicationContext context;
    @MockitoBean StringRedisTemplate redis;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("easyshell.ai.team.lookup-key-file", LOOKUP::toString);
        registry.add("easyshell.ai.team.execution.base-url", TeamConsultationEndToEndTest::endpoint);
        registry.add("easyshell.ai.team.execution.credential-reference", () -> {
            if (reference == null) throw new IllegalStateException("CONSULTATION_FIXTURE_NOT_COMMITTED");
            return reference;
        });
    }
    @AfterAll static void close() throws Exception {
        STUB.stop(0); Files.deleteIfExists(LOOKUP); Files.deleteIfExists(LOOKUP.getParent());
    }

    @Test void realSendCreatesPlanningTwoExpertsAndSummaryWithFourHttpAndSixCalls() throws Exception {
        assertThat(context.getBeansOfType(ModelExecutionPolicy.class)).hasSize(1);
        assertThat(context.getBeansOfType(TeamExecutionDependencies.ModelInputs.class)).hasSize(1);
        assertThat(context.getBeansOfType(TrustedRequestResolver.class)).hasSize(1);
        assertThat(context.getBeansOfType(TeamRuntimePolicy.class)).isEmpty();
        assertThat(context.getBeansOfType(TeamRuntimeInputs.class)).isEmpty();
        String token = new TransactionTemplate(transactions).execute(status -> {
            var user = new User(); user.setUsername("consultation-" + UUID.randomUUID());
            user.setPassword("synthetic-password"); user.setRole("USER"); user.setStatus(1);
            user = users.saveAndFlush(user);
            long generation = generations.initialize(user.getId());
            jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
            return jwt.generateAccessToken(user.getId(), user.getUsername(), generation);
        });
        mvc.perform(get("/api/v1/ai/team/sessions/missing")).andExpect(status().isUnauthorized());
        var created = postJson("/api/v1/ai/team/sessions", "{\"title\":\"Consultation\",\"mode\":\"GROUP\"}", token, UUID.randomUUID().toString());
        assertThat(created.path("status").asText()).isEqualTo("APPLIED");
        String session = created.at("/result/sessionId").asText(), topic = created.at("/result/topicId").asText();
        String path = "/api/v1/ai/team/sessions/" + session;
        var detail = getJson(path, token);
        assertThat(detail.at("/qualification/conversationAvailable").asBoolean()).isTrue();
        assertThat(detail.at("/qualification/executionAvailable").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("select runtime_mode from ai_chat_session where id=?", String.class, session))
                .isEqualTo("CONSULTATION_V1");
        assertThat(count("select count(*) from ai_team_participant where session_id=? and kind='AGENT'", session)).isEqualTo(3);
        String revision = getJson(path + "/topics", token).get(0).path("revision").asText();
        String body = json.writeValueAsString(Map.of("topicId", topic, "content", "Synthetic consultation question", "expectedTopicRevision", revision));
        String key = UUID.randomUUID().toString();
        var sent = postJson(path + "/messages", body, token, key);
        assertThat(sent.path("status").asText()).isEqualTo("APPLIED");
        String root = sent.at("/result/workItemIds/0").asText();
        // These values MUST be produced by admitWork and capturePlanning, never fixture SQL updates.
        assertThat(jdbc.queryForObject("select execution_plan from ai_team_work_item where id=?", String.class, root))
                .isEqualTo("ONE_ROUND_TWO_EXPERTS");
        assertThat(jdbc.queryForObject("select collaboration_stage from ai_team_work_item where id=?", String.class, root)).isEqualTo("PLANNING");
        assertThat(count("select max_calls from ai_team_work_item where id=?", root)).isEqualTo(6);
        assertThat(count("select max_model_calls from ai_team_work_item where id=?", root)).isEqualTo(4);
        assertThat(count("select max_children from ai_team_work_item where id=?", root)).isEqualTo(2);
        assertThat(count("select max_rounds from ai_team_work_item where id=?", root)).isEqualTo(1);
        assertThat(count("select max_depth from ai_team_work_item where id=?", root)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_model_input where work_item_id=? and model_phase='PLANNING'", root)).isEqualTo(1);
        assertThat(REQUESTS).isEmpty();
        for (int tick = 0; tick < 8 && REQUESTS.size() < 4; tick++) {
            worker.maintenanceTick();
            assertThat(worker.executionTick()).isIn(BoundedTeamWorker.TickResult.PROCESSED, BoundedTeamWorker.TickResult.IDLE);
        }
        assertThat(REQUESTS).hasSize(4);
        assertThat(json.readTree(REQUESTS.get(0)).at("/messages/0/content").asText())
                .contains("DIRECT", "CONSULT", "resourceQuestion", "safetyQuestion");
        assertThat(count("select count(*) from ai_team_call where session_id=?", session)).isEqualTo(6);
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='MODEL' and status='SUCCEEDED'", session)).isEqualTo(4);
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='CONSULTATION' and status='SUCCEEDED'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_team_work_item where parent_work_item_id=? and state='FINISHED' and outcome='COMPLETED'", root)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='CONSULTATION_REQUEST'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='CONSULTATION_REPLY'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='RESULT'", session)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_model_input where session_id=?", session)).isEqualTo(4);
        assertThat(count("select count(*) from ai_team_model_input where session_id=? and model_phase='EXPERT'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_team_model_input where session_id=? and model_phase='SUMMARY'", session)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_call c join ai_team_model_input i on i.id=c.model_input_id where c.session_id=? and c.call_kind='MODEL' and c.request_digest=i.input_digest and c.work_item_id=i.work_item_id and c.model_phase=i.model_phase", session)).isEqualTo(4);
        var result = getJson(path + "/work-items/" + root, token);
        assertThat(result.path("state").asText()).isEqualTo("FINISHED");
        assertThat(result.path("outcome").asText()).isEqualTo("COMPLETED");
        for (String raw : REQUESTS) {
            var payload = json.readTree(raw);
            assertThat(payload.path("model").asText()).isEqualTo(MODEL);
            assertThat(payload.path("max_tokens").asInt()).isEqualTo(512);
            assertThat(payload.path("tools").size()).isZero();
            assertThat(raw).doesNotContain(KEY);
        }
        assertThat(postJson(path + "/messages", body, token, key).path("receptionOperationId"))
                .isEqualTo(sent.path("receptionOperationId"));
        worker.maintenanceTick(); worker.executionTick();
        assertThat(REQUESTS).hasSize(4);
        var history = getJson(path + "/messages", token);
        assertThat(history.toString()).doesNotContain(KEY, reference, "configJson", "inputJson");
        assertThat(count("select count(distinct sender_agent_identity_id) from ai_chat_message where session_id=? and kind='CONSULTATION_REPLY'", session)).isEqualTo(2);
        assertThat(jdbc.queryForList("select sender_agent_identity_id from ai_chat_message where session_id=? and kind='CONSULTATION_REPLY'", String.class, session))
                .containsExactlyInAnyOrder(ProfessionalRegistration.operations().identityId(), ProfessionalRegistration.security().identityId());
        assertThat(jdbc.queryForObject("select content from ai_chat_message where session_id=? and kind='RESULT'", String.class, session))
                .isEqualTo("Synthetic final summary");
        rootOnlySessionStillUsesPlainAnswerPrompt(token);
    }

    private void rootOnlySessionStillUsesPlainAnswerPrompt(String token) throws Exception {
        // Create through the real service while its creation-only flag is off, then restore
        // the B3 provider. No session/ledger SQL writes or immutable runtime-mode conversion.
        var service = context.getBean(TeamService.class);
        var disabled = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        disabled.registerSingleton("creationFlag", (ConsultationPolicy) () -> false);
        JsonNode created;
        service.setConsultationPolicies(disabled.getBeanProvider(ConsultationPolicy.class));
        try {
            created = postJson("/api/v1/ai/team/sessions", "{\"title\":\"Existing root only\",\"mode\":\"GROUP\"}",
                    token, UUID.randomUUID().toString());
        } finally { service.setConsultationPolicies(context.getBeanProvider(ConsultationPolicy.class)); }
        String session = created.at("/result/sessionId").asText(), topic = created.at("/result/topicId").asText();
        String path = "/api/v1/ai/team/sessions/" + session;
        assertThat(jdbc.queryForObject("select runtime_mode from ai_chat_session where id=?", String.class, session))
                .isEqualTo("ROOT_ONLY");
        String revision = getJson(path + "/topics", token).get(0).path("revision").asText();
        String body = json.writeValueAsString(Map.of("topicId", topic, "content", "Existing ROOT_ONLY question",
                "expectedTopicRevision", revision));
        postJson(path + "/messages", body, token, UUID.randomUUID().toString());
        int before = REQUESTS.size();
        assertThat(worker.executionTick()).isEqualTo(BoundedTeamWorker.TickResult.PROCESSED);
        assertThat(REQUESTS).hasSize(before + 1);
        String prompt = json.readTree(REQUESTS.get(before)).at("/messages/0/content").asText();
        assertThat(prompt).isEqualTo("You are the team coordinator. Answer using the supplied conversation only. You have no tools.")
                .doesNotContain("DIRECT", "CONSULT", "resourceQuestion", "safetyQuestion");
        assertThat(jdbc.queryForObject("select content from ai_chat_message where session_id=? and kind='RESULT'", String.class, session))
                .isEqualTo("Synthetic ordinary answer");
        assertThat(jdbc.queryForObject("select runtime_mode from ai_chat_session where id=?", String.class, session))
                .isEqualTo("ROOT_ONLY");
    }
    long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }
    JsonNode getJson(String path, String token) throws Exception {
        return json.readTree(mvc.perform(get(path).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }
    JsonNode postJson(String path, String body, String token, String key) throws Exception {
        return json.readTree(mvc.perform(post(path).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType("application/json").content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }
    static String endpoint() { return "http://127.0.0.1:" + STUB.getAddress().getPort(); }
    static Path lookup() {
        try {
            Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "consultation-e2e-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path key = Files.createFile(dir.resolve("key"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(key, "synthetic-consultation-lookup-key-only"); return key;
        } catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }
    static HttpServer stub() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1); return;
                    }
                    int index = REQUESTS.size(); REQUESTS.add(request);
                    String answer = request.contains("Existing ROOT_ONLY question") ? "Synthetic ordinary answer"
                            : index == 0 ? "{\"type\":\"CONSULT\",\"resourceQuestion\":\"Check capacity\",\"safetyQuestion\":\"Check safety\"}"
                            : index == 3 ? "Synthetic final summary" : "Synthetic expert evidence";
                    String content = new ObjectMapper().writeValueAsString(answer);
                    String response = "data: {\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                            + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":" + content + "},\"finish_reason\":null}]}\n\n"
                            + "data: {\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"" + MODEL
                            + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":5,\"total_tokens\":12}}\n\ndata: [DONE]\n\n";
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes);
                }
            }); server.start(); return server;
        } catch (Exception failure) { throw new ExceptionInInitializerError(failure); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean static BeanPostProcessor manualWorkerLifecycle(ConfigurableListableBeanFactory factory) {
            return TeamRuntimeEndToEndTest.FixtureConfiguration.manualWorkerLifecycle(factory);
        }
        @Bean static BeanFactoryPostProcessor seedBeforeSettings() {
            return factory -> factory.getBeanDefinition("teamRuntimeSettings").setDependsOn("consultationCredentialFixture");
        }
        @Bean String consultationCredentialFixture(AiTeamCredentialWriter writer, AiTeamCredentialRepository metadata,
                PlatformTransactionManager transactions) {
            reference = new TransactionTemplate(transactions).execute(status -> {
                writer.writeOpenAiKey(KEY);
                var row = metadata.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
                row.setCredentialVersion(VERSION); metadata.saveAndFlush(row); return row.getCredentialRef();
            }); return reference;
        }
        @Bean RuntimeTrustedCatalog.TokenCounter syntheticConsultationCounter() {
            return new RuntimeTrustedCatalog.TokenCounter() {
                public String id() { return "synthetic-consultation-counter-v1"; }
                public long upperBound(FixedModelConfiguration c, String system, List<TeamModelAdapter.Turn> turns) {
                    if (!MODEL.equals(c.model()) || !"openai".equals(c.provider()) || !endpoint().equals(c.baseUrl())
                            || !"/v1/chat/completions".equals(c.chatCompletionsPath())) throw new IllegalArgumentException("SYNTHETIC_PROTOCOL_MISMATCH");
                    long tokens = 32L + system.getBytes(StandardCharsets.UTF_8).length;
                    for (var turn : turns) tokens += 16L + turn.text().getBytes(StandardCharsets.UTF_8).length;
                    return tokens;
                }
            };
        }
    }
}
