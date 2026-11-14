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
import com.easyshell.server.service.HostIdentityService;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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

/** Retirement races through real HTTP, capture, worker and resource identity services. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:team_bound_retirement_e2e;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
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
        "easyshell.ai.team.execution.worker-id=bound-retirement-e2e", "easyshell.ai.team.execution.max-output-tokens=512"
})
@ActiveProfiles("test") @AutoConfigureMockMvc
@Import(TeamBoundRetirementEndToEndTest.Fixture.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TeamBoundRetirementEndToEndTest {
    private static final String SOURCE_IP = "192.0.2.88";
    private static final String KEY = "synthetic-bound-provider-key";
    private static final String MODEL = "synthetic-consultation-v1";
    private static final Path LOOKUP = lookup();
    private static final List<String> REQUESTS = new CopyOnWriteArrayList<>();
    private static final HttpServer STUB = stub();
    private static volatile String reference;
    private static volatile CountDownLatch received;
    private static volatile CountDownLatch release;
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
    @Autowired HostIdentityService identities;
    @MockitoBean StringRedisTemplate redis;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("easyshell.ai.team.lookup-key-file", LOOKUP::toString);
        registry.add("easyshell.ai.team.execution.base-url", TeamBoundRetirementEndToEndTest::endpoint);
        registry.add("easyshell.ai.team.execution.credential-reference", () -> {
            if (reference == null) throw new IllegalStateException("CONSULTATION_FIXTURE_NOT_COMMITTED");
            return reference;
        });
    }

    @AfterAll static void close() throws Exception { STUB.stop(0); Files.deleteIfExists(LOOKUP); Files.deleteIfExists(LOOKUP.getParent()); }

    private Scenario captured() throws Exception {
        REQUESTS.clear();
        String host = "retirement-" + UUID.randomUUID();
        String otherHost = "outside-" + UUID.randomUUID();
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
            for (String id : List.of(host, otherHost)) {
                jdbc.update("INSERT INTO host_identity(agent_id,generation,active) VALUES(?,1,true)", id);
                jdbc.update("INSERT INTO agent(id,hostname,ip,status,cpu_usage,mem_usage,disk_usage) VALUES(?,?,?,1,12.5,25.0,37.5)", id, id, "198.51.100.10");
            }
            return new Actor(user.getId(), jwt.generateAccessToken(user.getId(), user.getUsername(), generation));
        });
        var authentication = new UsernamePasswordAuthenticationToken(actor.id(), null, List.of());
        String binding = resources.resolveOrCreate(ResourceType.HOST, host, authentication, SOURCE_IP).id();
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
        String input = jdbc.queryForObject("select input_json from ai_team_model_input where work_item_id=?", String.class, root);
        assertThat(input).contains(host).doesNotContain(otherHost, SOURCE_IP, KEY);
        assertThat(json.readTree(input).path("filteredFactsJson").asText())
                .doesNotContain(otherHost, SOURCE_IP, KEY, reference);
        return new Scenario(actor, session, root, path, host);
    }

    @Test void generationChangeBeforeClaimKeepsHistoryAndAllowsCancellation() throws Exception {
        var scenario = captured();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            var identity = identities.lock(scenario.host());
            identities.retire(identity);
            identities.activate(identities.lock(scenario.host()));
        });
        assertThat(identities.activeGeneration(scenario.host())).hasValue(2);
        worker.maintenanceTick();
        worker.executionTick();
        assertThat(REQUESTS).isEmpty();
        assertThat(count("select count(*) from ai_team_call where session_id=?", scenario.session())).isZero();
        assertThat(count("select count(*) from ai_team_work_item where session_id=?", scenario.session())).isEqualTo(1);
        assertThat(getJson(scenario.path() + "/messages", scenario.actor().token()).path("items").toString())
                .contains("Synthetic bound consultation");
        cancel(scenario);
        assertThat(count("select count(*) from ai_team_work_item where id=? and state='FINISHED' and outcome='CANCELLED'", scenario.root())).isEqualTo(1);
        assertTerminalEvent(scenario, "CANCELLED");
        worker.maintenanceTick(); worker.executionTick();
        assertThat(REQUESTS).isEmpty();
    }

    @Test void retiredWhileModelRunsRejectsLateAnswerAndCancellationEndsUnknown() throws Exception {
        var scenario = captured();
        received = new CountDownLatch(1);
        release = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(worker::executionTick);
            assertThat(received.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(count("select count(*) from ai_team_call where session_id=? and call_kind='MODEL' and status='RUNNING'", scenario.session())).isEqualTo(1);
            new TransactionTemplate(transactions).executeWithoutResult(status -> identities.retire(identities.lock(scenario.host())));
            release.countDown();
            assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo(BoundedTeamWorker.TickResult.FAILED);
            assertThat(count("select count(*) from ai_chat_message where session_id=? and kind='RESULT'", scenario.session())).isZero();
            assertThat(count("select count(*) from ai_team_call where session_id=? and status='RUNNING'", scenario.session())).isEqualTo(1);
            cancel(scenario);
            assertThat(count("select count(*) from ai_team_work_item where id=? and state='FINISHED' and outcome='UNKNOWN'", scenario.root())).isEqualTo(1);
            assertTerminalEvent(scenario, "UNKNOWN");
            worker.maintenanceTick(); worker.executionTick();
            assertThat(REQUESTS).hasSize(1);
            assertThat(getJson(scenario.path() + "/messages", scenario.actor().token()).path("items").toString()).contains("Synthetic bound consultation");
        } finally {
            release.countDown(); executor.shutdownNow(); received = null; release = null;
        }
    }

    private void cancel(Scenario s) throws Exception {
        String revision = getJson(s.path() + "/work-items/" + s.root(), s.actor().token()).path("revision").asText();
        postJson(s.path() + "/work-items/" + s.root() + "/cancel", json.writeValueAsString(Map.of("expectedRevision", revision)), s.actor().token(), UUID.randomUUID().toString());
    }

    private void assertTerminalEvent(Scenario s, String outcome) throws Exception {
        var events = getJson(s.path() + "/events", s.actor().token()).path("items");
        assertThat(events.isArray()).isTrue();
        boolean terminal = false;
        for (var event : events) {
            if (event.path("type").asText().equals("work_item.changed")
                    && event.path("payload").path("workItemId").asText().equals(s.root())
                    && event.path("payload").path("outcome").asText().equals(outcome)
                    && event.path("actor").toString().contains(Long.toString(s.actor().id()))) terminal = true;
        }
        assertThat(terminal).isTrue();
    }
    private record Scenario(Actor actor, String session, String root, String path, String host) { }

    private long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }
    private JsonNode getJson(String path, String token) throws Exception {
        return json.readTree(mvc.perform(get(path).header("Authorization", "Bearer " + token).with(request -> {
            request.setRemoteAddr(SOURCE_IP); return request;
        })).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data");
    }
    private JsonNode postJson(String path, String body, String token, String key) throws Exception {
        var envelope = json.readTree(mvc.perform(post(path).header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                .contentType("application/json").content(body).with(request -> { request.setRemoteAddr(SOURCE_IP); return request; }))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(envelope.path("code").asInt()).isEqualTo(200);
        return envelope.path("data");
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
                    REQUESTS.add(request);
                    var arrived = received; var gate = release;
                    if (arrived != null && gate != null) {
                        arrived.countDown();
                        try { if (!gate.await(10, TimeUnit.SECONDS)) return; }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                    }
                    String answer = "{\"type\":\"DIRECT\",\"answer\":\"Synthetic late answer\"}";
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
