package com.easyshell.server.config.schema;

import com.easyshell.server.ai.orchestrator.*;
import com.easyshell.server.ai.service.*;
import com.easyshell.server.ai.service.stream.*;
import com.easyshell.server.security.JwtUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Real setup, security and persistence on the production migration chain, with a stubbed engine and Redis. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "spring.datasource.url=jdbc:h2:mem:testdb;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        "easyshell.setup.token=final-http-fixture-setup-token",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect"})
@ActiveProfiles({"test","workspace-final"})
@DirtiesContext
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinalWorkspaceHttpTest {
    @MockitoBean StringRedisTemplate redis;
    @MockitoBean OrchestratorEngine engine;
    @LocalServerPort int port;
    private RestClient http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtUtils jwt;
    @Autowired ChatRunStore runs;
    @Autowired com.easyshell.server.config.HostAclStartupBarrier startupBarrier;
    private String token;
    private long actor;

    @BeforeAll void initializeSite() {
        http = RestClient.builder().baseUrl("http://127.0.0.1:" + port)
                .messageConverters(converters -> {
                    converters.removeIf(converter ->
                            converter instanceof org.springframework.http.converter.AbstractJacksonHttpMessageConverter);
                    converters.add(new MappingJackson2HttpMessageConverter(
                            new ObjectMapper().findAndRegisterModules()));
                })
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
        assertThat(startupBarrier.isOpen()).as("Real startup runner must commit identity/default data and open its barrier").isTrue();
        var setupStatus=http.get().uri("/api/v1/setup/status").retrieve().toEntity(JsonNode.class);
        assertThat(setupStatus.getStatusCode()).as("setup status: %s",setupStatus.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(setupStatus.getBody().required("data").required("initialized").booleanValue()).isFalse();
        var blocked=http.get().uri("/api/v1/ai/chat/sessions").retrieve().toEntity(JsonNode.class);
        assertThat(blocked.getStatusCode()).as("pre-setup response: %s",blocked.getBody()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(blocked.getBody().path("message").asText()).isEqualTo("SETUP_REQUIRED");
        var completed=http.post().uri("/api/v1/setup/complete").body(Map.of(
                "setupToken","final-http-fixture-setup-token",
                "username","final-http-bootstrap",
                "password","fixture-password-123",
                "externalUrl","http://localhost:18880")).retrieve().toEntity(JsonNode.class);
        assertThat(completed.getStatusCode()).as("real setup response: %s",completed.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(completed.getBody().path("code").asInt()).isEqualTo(200);
        var ready=http.get().uri("/api/v1/setup/status").retrieve().toEntity(JsonNode.class);
        assertThat(ready.getBody().path("data").path("initialized").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='SETUP_COMPLETE'",Integer.class)).isEqualTo(1);
    }

    @BeforeEach void actor() {
        actor=Math.abs(UUID.randomUUID().getMostSignificantBits()%1000000000L)+1000;
        jdbc.update("INSERT INTO sys_user(id,status,role,username,password) VALUES(?,1,'USER',?,'test-hash')",actor,"http-"+actor);
        jdbc.update("INSERT INTO user_refresh_generation(user_id,generation) VALUES(?,0)",actor);
        token=jwt.generateAccessToken(actor,"http-"+actor,0);
    }
    @Test void workspaceHistoryAndUsageRequireAuthenticationAndTeamHistoryIsRetired() {
        var history=request(HttpMethod.GET,"/api/v1/ai/chat/sessions",null,null);
        assertThat(history.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(history.getBody().path("code").asInt()).isEqualTo(200);
        assertThat(history.getBody().path("data").isArray()).isTrue();
        assertThat(request(HttpMethod.GET,"/api/v1/ai/team/history",null,null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var usage=request(HttpMethod.GET,"/api/ai/usage?from=2026-01-01T00:00:00Z&to=2026-01-02T00:00:00Z",null,null);
        assertThat(usage.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(usage.getBody().path("data").path("coverage").asText()).isEqualTo("RECORDED_CHAT_ONLY");
        assertThat(http.get().uri("/api/v1/ai/chat/sessions").retrieve().toEntity(String.class).getStatusCode())
                .isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
    }
    @Test void finalRejectsBothLegacyWriteEntrypointsWithoutStartingAnything() {
        int sessions=jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session",Integer.class);
        int messages=jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message",Integer.class);
        int submissions=jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission",Integer.class);
        var removed=request(HttpMethod.POST,"/api/v1/ai/chat",Map.of("message","must not execute"),null);
        assertThat(removed.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var rejected=request(HttpMethod.POST,"/api/v1/ai/chat/stream",Map.of("message","must not execute"),null);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(rejected.getBody().path("message").asText()).isEqualTo("USE_RUN_SUBMISSION");
        assertThat(rejected.getBody().path("code").asInt()).isEqualTo(409);
        assertThat(rejected.getHeaders().getContentType()).isNotNull();
        assertThat(rejected.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_session",Integer.class)).isEqualTo(sessions);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_message",Integer.class)).isEqualTo(messages);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission",Integer.class)).isEqualTo(submissions);
        verifyNoInteractions(engine);
    }
    @Test void legacyAgentCrudIsRetiredButSlotAndDiscoveryApisRemainAvailable() {
        Integer before=jdbc.queryForObject("SELECT COUNT(*) FROM agent_definitions",Integer.class);
        var definition=Map.of("name","forged-agent","mode","primary","permissions","[]","systemPrompt","forged");
        for(var operation:List.of(
                Map.entry(HttpMethod.GET,"/api/agents"),
                Map.entry(HttpMethod.GET,"/api/agents/999999"),
                Map.entry(HttpMethod.POST,"/api/agents"),
                Map.entry(HttpMethod.PUT,"/api/agents/999999"),
                Map.entry(HttpMethod.PATCH,"/api/agents/999999/toggle"),
                Map.entry(HttpMethod.DELETE,"/api/agents/999999"))) {
            var response=request(operation.getKey(),operation.getValue(),definition,null);
            assertThat(response.getStatusCode()).as(operation.toString()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().path("message").asText()).isEqualTo("LEGACY_AGENT_CRUD_RETIRED_USE_DEFAULT_SLOTS");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_definitions",Integer.class)).isEqualTo(before);
        var defaults=request(HttpMethod.GET,"/api/agents/defaults",null,null);
        assertThat(defaults.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(defaults.getBody().path("data").path("slots").size()).isEqualTo(3);
        assertThat(request(HttpMethod.PUT,"/api/agents/default-selection",Map.of("key","expert"),null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(request(HttpMethod.PUT,"/api/agents/defaults/expert",Map.of("displayName","HTTP expert","systemPrompt","Analyze platform evidence"),null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(request(HttpMethod.POST,"/api/agents/defaults/expert/reset",null,null).getStatusCode()).isEqualTo(HttpStatus.OK);
        for(String path:List.of("/api/agents/available-providers","/api/agents/available-tools"))
            assertThat(request(HttpMethod.GET,path,null,null).getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
    }
    @Test void submitRequiresHeaderAndRepeatedSubmissionDoesNotRunAgain()throws Exception {
        when(engine.process(any(OrchestratorRequest.class),any(OrchestrationRun.class))).thenReturn(Flux.just(AgentEvent.error("fixture completion")));
        String key="http-"+UUID.randomUUID();
        var body=Map.of("message","hello final","enableTools",false);
        assertThat(request(HttpMethod.POST,"/api/v1/ai/chat/runs",body,null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var first=request(HttpMethod.POST,"/api/v1/ai/chat/runs",body,key);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().path("code").asInt()).isEqualTo(200);
        var data=first.getBody().path("data");
        assertThat(data.path("status").asText()).isEqualTo("ASSOCIATED");
        String id=data.path("runId").asText(),session=data.path("sessionId").asText();
        assertThat(id).isNotBlank();assertThat(session).isNotBlank();
        var repeated=request(HttpMethod.POST,"/api/v1/ai/chat/runs",body,key);
        assertThat(repeated.getBody().path("data").path("runId").asText()).isEqualTo(id);
        var lookup=request(HttpMethod.GET,"/api/v1/ai/chat/runs/submission",null,key);
        assertThat(lookup.getBody().path("data").path("runId").asText()).isEqualTo(id);
        var recovery=request(HttpMethod.GET,"/api/v1/ai/chat/sessions/"+session+"/recovery",null,null);
        assertThat(recovery.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recovery.getBody().path("data").path("sessionId").asText()).isEqualTo(session);
        assertThat(request(HttpMethod.POST,"/api/v1/ai/chat/runs",Map.of("message","changed"),key).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_submission WHERE user_id=? AND state='ASSOCIATED'",
                String.class, actor)).containsExactly(id);
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=?",
                String.class, session)).containsExactly(id);
        verify(engine,timeout(5000).times(1)).process(any(OrchestratorRequest.class),any(OrchestrationRun.class));
    }
    @Test void persistedRecoveryDoesNotSubmitAndChildWritesAreRejected() throws Exception {
        String parent=UUID.randomUUID().toString(),child=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,?,?,0)",parent,actor,"parent");
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count,parent_session_id) VALUES(?,?,?,0,?)",child,actor,"child",parent);
        var event=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        event.put("type","CONTENT");event.put("content","retained SSE proof");
        runs.save(new ChatRunRecord(new AiChatRuns.Snapshot(run,child,"COMPLETED",1,1,"retained",false,
                List.of(new AiChatRuns.Event(1,event)),"PERSISTENT",null),true));
        var recovered=request(HttpMethod.GET,"/api/v1/ai/chat/sessions/"+child+"/recovery",null,null);
        assertThat(recovered.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(recovered.getBody().path("data").path("run").path("runId").asText()).isEqualTo(run);
        var eventHeaders=new HttpHeaders();eventHeaders.setBearerAuth(token);eventHeaders.set("Last-Event-ID","invalid");
        eventHeaders.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        var invalidCursor=sse(run,eventHeaders);
        assertThat(invalidCursor.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalidCursor.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(new ObjectMapper().readTree(invalidCursor.getBody()).required("code").asInt()).isEqualTo(400);
        eventHeaders.set("Last-Event-ID","0");
        var events=sse(run,eventHeaders);
        assertThat(events.getStatusCode()).as("SSE response: %s",events.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(events.getHeaders().getContentType()).isNotNull();
        assertThat(events.getHeaders().getContentType().isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isTrue();
        assertThat(events.getHeaders().getFirst("X-Accel-Buffering")).isEqualTo("no");
        assertThat(events.getHeaders().getCacheControl()).contains("no-cache");
        assertThat(events.getBody()).contains("id:1");
        String data = events.getBody().lines().filter(line -> line.startsWith("data:"))
                .map(line -> line.substring("data:".length()).stripLeading()).findFirst().orElseThrow();
        var payload = new ObjectMapper().readTree(data);
        assertThat(payload.path("type").asText()).isEqualTo("CONTENT");
        assertThat(payload.path("content").asText()).isEqualTo("retained SSE proof");
        eventHeaders.set("Last-Event-ID","1");
        var drained=sse(run,eventHeaders);
        assertThat(drained.getStatusCode()).as("drained SSE response: %s",drained.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(drained.getBody()==null?"":drained.getBody()).doesNotContain("retained SSE proof");
        assertThat(http.get().uri("/api/v1/ai/chat/runs/"+run+"/events").retrieve()
                .toEntity(String.class).getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN);
        jdbc.update("INSERT INTO ai_chat_message(session_id,role,content,process_data) VALUES(?,'assistant','retained','[]')",child);
        String base="/api/v1/ai/chat/sessions/"+child;
        for(var response:List.of(
                request(HttpMethod.POST,"/api/v1/ai/chat/runs",Map.of("sessionId",child,"message","forged"),UUID.randomUUID().toString()),
                request(HttpMethod.POST,base+"/process-data",Map.of("processData","{}"),null),
                request(HttpMethod.POST,base+"/plan/confirm",Map.of("planId","forged"),null))) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(response.getBody().required("errorCode").asText()).isEqualTo("CHAT_ADMISSION_REJECTED");
        }
        assertThat(jdbc.queryForList("SELECT process_data FROM ai_chat_message WHERE session_id=?",String.class,child))
                .containsExactly("[]");
        assertThat(jdbc.queryForList("SELECT run_id FROM ai_chat_run_snapshot WHERE session_id=?",String.class,child))
                .containsExactly(run);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission WHERE user_id=?",Integer.class,actor)).isZero();
        verifyNoInteractions(engine);
    }
    private ResponseEntity<JsonNode> request(HttpMethod method,String path,Object body,String key) {
        var spec=http.method(method).uri(path).headers(headers -> {
            headers.setBearerAuth(token);headers.setContentType(MediaType.APPLICATION_JSON);
            if(key!=null)headers.set("Idempotency-Key",key);
        });
        if(body!=null)spec.body(body);
        return spec.retrieve().toEntity(JsonNode.class);
    }
    private ResponseEntity<String> sse(String run,HttpHeaders headers) {
        return http.method(HttpMethod.GET).uri("/api/v1/ai/chat/runs/"+run+"/events")
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .retrieve().toEntity(String.class);
    }
}
