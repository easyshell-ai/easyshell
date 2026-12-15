package com.easyshell.server.workflow;

import com.easyshell.server.config.WebSocketAuthInterceptor;
import com.easyshell.server.model.entity.Agent;
import com.easyshell.server.model.entity.Job;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.JobRepository;
import com.easyshell.server.service.HostAclService;
import com.easyshell.server.service.HostIdentityService;
import com.easyshell.server.service.JobSendLedger;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.websocket.AgentWebSocketHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Exercise real dispatch and receipt handling, replacing only the remote end of the socket. */
abstract class WorkflowAgentTestSupport {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl();
        registry.add("spring.datasource.url", () -> url);
    }

    @Autowired private AgentWebSocketHandler transport;
    @Autowired private AgentRepository agents;
    @Autowired private JobSendLedger sendLedger;
    @Autowired HostIdentityService identities;
    @Autowired HostAclService acl;
    @Autowired JobRepository jobs;
    @Autowired JdbcTemplate jdbc;

    private final ObjectMapper wire = new ObjectMapper();
    private final List<WebSocketSession> sockets = new ArrayList<>();

    @AfterEach
    void disconnectAgents() {
        for (var socket : sockets) transport.afterConnectionClosed(socket, CloseStatus.NORMAL);
    }

    BoundAgent connectAgent(String agentId, long ownerId) throws Exception {
        Agent agent = new Agent();
        agent.setId(agentId);
        agent.setHostname("workflow-test-host");
        agent.setIp("127.0.0.1");
        agent.setStatus(1);
        agents.saveAndFlush(agent);
        identities.initializeExisting(List.of(agentId));
        assertThat(acl.isActiveGeneration(ownerId, agentId, 1L)).isTrue();

        var socket = mock(StandardWebSocketSession.class);
        var nativeSocket = mock(org.apache.tomcat.websocket.WsSession.class);
        when(nativeSocket.getUserProperties()).thenReturn(new HashMap<>());
        when(socket.getNativeSession()).thenReturn(nativeSocket);
        var expiry = Instant.now().plusSeconds(3600);
        when(socket.getAttributes()).thenReturn(Map.of(
                WebSocketAuthInterceptor.ATTR_AGENT_ID, agentId,
                WebSocketAuthInterceptor.ATTR_AGENT_GENERATION, 1L,
                WebSocketAuthInterceptor.ATTR_AGENT_EXPIRES_AT, expiry,
                WebSocketAuthInterceptor.ATTR_AGENT_AUTH_KIND, WebSocketAuthInterceptor.AgentAuthKind.BOUND,
                WebSocketAuthInterceptor.ATTR_BOUND_AGENT, new WebSocketAuthInterceptor.BoundAgent(agentId, 1L, expiry)));
        when(socket.getId()).thenReturn("workflow-socket-" + agentId);
        when(socket.isOpen()).thenReturn(true);
        var remote = new BoundAgent(agentId, socket);
        doAnswer(call -> {
            TextMessage message = call.getArgument(0);
            JsonNode payload = wire.readTree(message.getPayload());
            String jobId = payload.path("jobId").asText();
            // Capture evidence at write time; assert on the test thread even if the sender catches errors.
            remote.frames.add(new Frame(payload, sendLedger.hasAttempt(jobId)));
            return null;
        }).when(socket).sendMessage(any());
        sockets.add(socket);
        transport.afterConnectionEstablished(socket);
        assertThat(transport.isBoundConnected(agentId)).isTrue();
        return remote;
    }

    private record Frame(JsonNode payload, boolean claimedBeforeSend) {}

    final class BoundAgent {
        private final String agentId;
        private final WebSocketSession socket;
        private final LinkedBlockingQueue<Frame> frames = new LinkedBlockingQueue<>();

        private BoundAgent(String agentId, WebSocketSession socket) {
            this.agentId = agentId;
            this.socket = socket;
        }

        Job receive(String script, Duration timeout) throws InterruptedException {
            Frame frame = frames.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            assertThat(frame).as("execute frame for %s", agentId).isNotNull();
            assertThat(frame.claimedBeforeSend()).isTrue();
            JsonNode payload = frame.payload();
            assertThat(payload.path("type").asText()).isEqualTo("execute");
            assertThat(payload.path("script").asText()).isEqualTo(script);
            assertThat(payload.path("timeout").asInt()).isEqualTo(60);
            Job job = jobs.findById(payload.path("jobId").asText()).orElseThrow();
            assertThat(job.getAgentId()).isEqualTo(agentId);
            assertThat(job.getTaskId()).isEqualTo(payload.path("taskId").asText());
            assertThat(job.getStatus()).isEqualTo(1);
            assertAttempt(job, "SEND_STARTED");
            return job;
        }

        void succeed(Job job, String output) throws Exception {
            transport.handleMessage(socket, new TextMessage(wire.writeValueAsString(Map.of(
                    "type", "result", "jobId", job.getId(), "status", 2, "exitCode", 0, "output", output))));
            assertAttempt(job, "RESULT");
            assertThat(jobs.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(2);
        }

        void assertDispatchCount(int expected) {
            assertThat(frames).as("unexpected frames for %s", agentId).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM job_send_attempt WHERE agent_id = ?",
                    Integer.class, agentId)).isEqualTo(expected);
        }

        private void assertAttempt(Job job, String state) {
            assertThat(jdbc.queryForObject("""
                    SELECT state FROM job_send_attempt
                    WHERE job_id = ? AND agent_id = ? AND generation = 1 AND auth_kind = 'BOUND'
                    """, String.class, job.getId(), agentId)).isEqualTo(state);
        }
    }
}
