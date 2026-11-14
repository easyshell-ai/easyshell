package com.easyshell.server.ai.team.config;

import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.agent.AgentDefinition;
import com.easyshell.server.ai.agent.AgentDefinitionRepository;
import com.easyshell.server.ai.team.credential.*;
import com.easyshell.server.ai.team.model.*;
import com.easyshell.server.ai.team.runtime.RuntimeTrustedCatalog;
import com.easyshell.server.ai.team.runtime.ProfessionalRegistration;
import com.easyshell.server.ai.team.worker.BoundedTeamWorker;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRefreshGenerationRepository;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import com.sun.net.httpserver.HttpServer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Bound consultation through the real HTTP, admission, capture and worker path. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team_bound_consultation_e2e;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "easyshell.ai.team.enabled=true", "easyshell.ai.team.execution.enabled=true",
        "easyshell.ai.team.consultation.enabled=true", "easyshell.ai.team.bound-read.enabled=true",
        "easyshell.ai.team.lookup-version=1",
        "easyshell.ai.team.consultation.operations-tokens=12000",
        "easyshell.ai.team.consultation.security-tokens=12000",
        "easyshell.ai.team.consultation.summary-tokens=24000",
        "easyshell.ai.team.execution.provider=openai", "easyshell.ai.team.execution.model=synthetic-consultation-v1",
        "easyshell.ai.team.execution.chat-completions-path=/v1/chat/completions",
        "easyshell.ai.team.execution.counter-models=synthetic-consultation-v1",
        "easyshell.ai.team.execution.counter-id=synthetic-consultation-counter-v1",
        "easyshell.ai.team.execution.credential-version=11111111-1111-4111-8111-111111111111",
        "easyshell.ai.team.execution.worker-id=bound-consultation-e2e", "easyshell.ai.team.execution.max-output-tokens=512"
})
@ActiveProfiles("test") @AutoConfigureMockMvc
@Import(TeamBoundConsultationEndToEndTest.Fixture.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TeamBoundConsultationEndToEndTest {
    private static final String HOST = "bound-fixture-host";
    private static final String OTHER_HOST = "outside-fixture-host";
    private static final String SOURCE_IP = "192.0.2.88";
    private static final String KEY = "synthetic-bound-provider-key";
    private static final String MODEL = "synthetic-consultation-v1";
    private static final Path LOOKUP = lookup();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer STUB = stub();
    private static volatile String reference;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired UserRepository users;
    @Autowired UserRefreshGenerationRepository generations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ResourceAgentService resources;
    @Autowired AgentDefinitionRepository templates;
    @Autowired BoundedTeamWorker worker;
    @MockitoBean StringRedisTemplate redis;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("easyshell.ai.team.lookup-key-file", LOOKUP::toString);
        registry.add("easyshell.ai.team.execution.base-url", TeamBoundConsultationEndToEndTest::endpoint);
        registry.add("easyshell.ai.team.execution.credential-reference", () -> {
            if (reference == null) throw new IllegalStateException("CONSULTATION_FIXTURE_NOT_COMMITTED");
            return reference;
        });
    }

    @AfterAll static void close() throws Exception { STUB.stop(0); Files.deleteIfExists(LOOKUP); Files.deleteIfExists(LOOKUP.getParent()); }

    @Test void boundConsultationCapturesOnlyItsHostAndReplaysWithoutDispatch() throws Exception {
        REQUESTS.clear();
        var actor = new TransactionTemplate(transactions).execute(status -> {
            var user = new User();
            user.setUsername("bound-consultation-" + UUID.randomUUID());
            user.setPassword("synthetic-password"); user.setRole("USER"); user.setStatus(1);
            user = users.saveAndFlush(user);
            long generation = generations.initialize(user.getId());
            jdbc.update("UPDATE lite_setup_state SET initialized=1 WHERE id=1");
            if (templates.findByNameAndEnabledTrue(ResourceAgentService.HOST_TEMPLATE_KEY).isEmpty()) {
                var template = new AgentDefinition(); template.setName(ResourceAgentService.HOST_TEMPLATE_KEY);
                template.setMode("primary"); template.setPermissions("[]"); template.setSystemPrompt("fixture");
                template.setMaxIterations(1); template.setEnabled(true); templates.saveAndFlush(template);
            }
            for (String host : List.of(HOST, OTHER_HOST)) {
                jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", host);
                jdbc.update("INSERT INTO agent(id,hostname,ip,status,cpu_usage,mem_usage,disk_usage) VALUES(?,?,?,1,12.5,25.0,37.5)", host, host, "198.51.100.10");
            }
            return new Actor(user.getId(), jwt.generateAccessToken(user.getId(), user.getUsername(), generation));
        });
        var authentication = new UsernamePasswordAuthenticationToken(actor.id(), null, List.of());
        String binding = resources.resolveOrCreate(ResourceType.HOST, HOST, authentication, SOURCE_IP).id();
        var created = postJson("/api/v1/ai/team/sessions", json.writeValueAsString(Map.of(
                "title", "Bound consultation", "mode", "GROUP", "resourceAgentId", binding)), actor.token(), UUID.randomUUID().toString());
        assertThat(created.path("status").asText()).isEqualTo("APPLIED");
        String session = created.at("/result/sessionId").asText();
        String topic = created.at("/result/topicId").asText();
        String path = "/api/v1/ai/team/sessions/" + session;
        assertThat(count("select count(*) from ai_team_participant where session_id=? and kind='AGENT'", session)).isEqualTo(4);
        assertThat(count("select count(*) from ai_team_participant p join ai_team_identity i on i.id=p.agent_identity_id where p.session_id=? and p.role='RESOURCE_REPRESENTATIVE' and p.resource_agent_id=? and i.resource_agent_id=?", session, binding, binding)).isEqualTo(1);
        for (var registration : List.of(ProfessionalRegistration.coordinator(), ProfessionalRegistration.operations(), ProfessionalRegistration.security())) {
            assertThat(count("select count(*) from ai_team_participant p join ai_team_identity i on i.id=p.agent_identity_id where p.session_id=? and i.id=? and i.registration_key=? and p.template_ref=i.template_ref", session, registration.identityId(), registration.registrationKey())).isEqualTo(1);
        }
        String revision = getJson(path + "/topics", actor.token()).get(0).path("revision").asText();
        String body = json.writeValueAsString(Map.of("topicId", topic, "content", "Synthetic bound consultation", "expectedTopicRevision", revision));
        String key = UUID.randomUUID().toString();
        var sent = postJson(path + "/messages", body, actor.token(), key);
        assertThat(sent.path("status").asText()).isEqualTo("APPLIED");
        String root = sent.at("/result/workItemIds/0").asText();
        assertThat(count("select count(*) from ai_team_work_item where id=? and scope_schema_version=2 and binding_resource_agent_id=?", root, binding)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_model_input where work_item_id=? and input_schema_version=3", root)).isEqualTo(1);
        assertThat(REQUESTS).isEmpty();
        for (int tick = 0; tick < 8 && REQUESTS.size() < 4; tick++) {
            worker.maintenanceTick();
            assertThat(worker.executionTick()).isIn(BoundedTeamWorker.TickResult.PROCESSED, BoundedTeamWorker.TickResult.IDLE);
        }
        assertThat(REQUESTS).hasSize(4);
        assertThat(count("select count(*) from ai_team_call where session_id=?", session)).isEqualTo(6);
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='MODEL' and status='SUCCEEDED'", session)).isEqualTo(4);
        assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='CONSULTATION' and status='SUCCEEDED'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='CONSULTATION_REQUEST'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='CONSULTATION_REPLY'", session)).isEqualTo(2);
        assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='RESULT'", session)).isEqualTo(1);
        assertThat(count("select count(*) from ai_team_model_input where session_id=? and input_schema_version=3", session)).isEqualTo(4);
        var inputs = jdbc.queryForList("select input_json from ai_team_model_input where session_id=?", String.class, session);
        assertThat(inputs).hasSize(4);
        for (String input : inputs) {
            assertThat(input).contains(HOST, "12.5", "25.0", "37.5")
                    .doesNotContain(OTHER_HOST, SOURCE_IP, KEY);
            var envelope = json.readTree(input);
            assertThat(envelope.path("filteredFactsJson").asText())
                    .doesNotContain(OTHER_HOST, SOURCE_IP, KEY, reference);
        }
        for (String raw : REQUESTS) {
            assertThat(json.readTree(raw).path("tools").size()).isZero();
            assertThat(raw).doesNotContain(OTHER_HOST, SOURCE_IP, KEY, reference);
        }
        assertThat(postJson(path + "/messages", body, actor.token(), key).path("receptionOperationId"))
                .isEqualTo(sent.path("receptionOperationId"));
        worker.maintenanceTick(); worker.executionTick();
        assertThat(REQUESTS).hasSize(4);
    }

    private long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }
    private JsonNode getJson(String path, String token) throws Exception {
        return json.readTree(mvc.perform(get(path).header("Authorization", "Bearer " + token).with(request -> {
            request.setRemoteAddr(SOURCE_IP); return request;
        })).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }
    private JsonNode postJson(String path, String body, String token, String key) throws Exception {
        return json.readTree(mvc.perform(post(path).header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                .contentType("application/json").content(body).with(request -> { request.setRemoteAddr(SOURCE_IP); return request; }))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }
    private record Actor(long id, String token) { }

    private static String endpoint() { return "http://127.0.0.1:" + STUB.getAddress().getPort(); }
    private static Path lookup() {
        try {
            Path dir = Files.createTempDirectory(Path.of("/tmp/opencode"), "bound-consultation-",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path file = Files.createFile(dir.resolve("key"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(file, "synthetic-bound-lookup-key-for-e2e-only"); return file;
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    private static HttpServer stub() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    if (!("Bearer " + KEY).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        exchange.sendResponseHeaders(401, -1); return;
                    }
                    int index = REQUESTS.size(); REQUESTS.add(request);
                    String answer = index == 0 ? "{\"type\":\"CONSULT\",\"resourceQuestion\":\"Check capacity\",\"safetyQuestion\":\"Check safety\"}"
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
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean static BeanPostProcessor manualWorkerLifecycle(ConfigurableListableBeanFactory factory) {
            return TeamRuntimeEndToEndTest.FixtureConfiguration.manualWorkerLifecycle(factory);
        }
        @Bean static BeanFactoryPostProcessor seedBeforeSettings() {
            return factory -> factory.getBeanDefinition("teamRuntimeSettings").setDependsOn("boundCredentialFixture");
        }
        @Bean String boundCredentialFixture(AiTeamCredentialWriter writer, AiTeamCredentialRepository metadata,
                PlatformTransactionManager transactions) {
            reference = new TransactionTemplate(transactions).execute(status -> {
                writer.writeOpenAiKey(KEY);
                var row = metadata.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY).orElseThrow();
                row.setCredentialVersion("11111111-1111-4111-8111-111111111111"); metadata.saveAndFlush(row);
                return row.getCredentialRef();
            }); return reference;
        }
        @Bean RuntimeTrustedCatalog.TokenCounter syntheticCounter() {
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
