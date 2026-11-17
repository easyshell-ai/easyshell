package com.easyshell.server.ai.controller;

import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.resource.ResourceAgentService;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.service.ResourceSessionService;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real application wiring and isolated H2 repositories; no model or host execution. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:resource_session_wiring;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=MySQL")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ResourceSessionWiringTest {
    @MockitoBean StringRedisTemplate redis;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired UserRepository users;
    @Autowired ClusterRepository clusters;
    @Autowired AiChatSessionRepository sessions;
    @Autowired AiChatMessageRepository messages;
    @Autowired ResourceAgentService resources;
    @Autowired ResourceSessionService resourceSessions;
    @Autowired com.easyshell.server.ai.security.AiLegacySessionWriter legacyWriter;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.easyshell.server.config.HostAclStartupBarrier startupBarrier;

    @BeforeEach void initializeTestSetup() {
        // Like WorkflowApiContractTest, model an initialized deployment in the test database.
        // Keep the real startup filter and security filter chain active.
        assertThat(startupBarrier.isOpen()).isTrue();
        committed(() -> {
            assertThat(jdbc.update("UPDATE lite_setup_state SET initialized = 1 WHERE id = 1")).isEqualTo(1);
            return null;
        });
    }

    /** Commit fixtures before domain REQUIRES_NEW transactions inspect them. */
    private <T> T committed(java.util.function.Supplier<T> work) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction.execute(status -> work.get());
    }

    private User account() {
        User user = new User();
        user.setUsername("resource-test-" + UUID.randomUUID());
        user.setPassword("synthetic-not-a-login-credential");
        user.setRole("USER");
        return committed(() -> users.saveAndFlush(user));
    }

    private Authentication actor(User user) {
        return new UsernamePasswordAuthenticationToken(user.getId(), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
    }

    @Test void emptyBoundTopicPersistsAndRetiredHistoryRemainsGloballyReadable() throws Exception {
        User first = account(), second = account();
        Cluster cluster = committed(() -> {
            Cluster fixture = new Cluster();
            fixture.setName("resource-test-" + UUID.randomUUID());
            return clusters.saveAndFlush(fixture);
        });
        var identity = resources.resolveOrCreate(ResourceType.CLUSTER, cluster.getId().toString(), actor(first), "local");
        String id = identity.id();
        mvc.perform(post("/api/v1/ai/resource-agents/resolve").with(authentication(actor(second)))
                        .contentType("application/json").content("{\"resourceType\":\"CLUSTER\",\"resourceId\":\""
                                + cluster.getId() + "\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id))
                .andExpect(jsonPath("$.data.scope").doesNotExist());
        mvc.perform(get("/api/v1/ai/resource-agents/{id}", id).with(authentication(actor(second))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(id));
        var result = mvc.perform(post("/api/v1/ai/resource-agents/{id}/sessions", id)
                        .with(authentication(actor(first))).contentType("application/json").content("{\"title\":\"Topic\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.session.resourceAgentId").value(id))
                .andExpect(jsonPath("$.data.resourceAgent.qualification.executionAvailable").value(false))
                .andReturn();
        String sessionId = mapper.readTree(result.getResponse().getContentAsString()).at("/data/session/id").asText();
        assertThat(sessions.findById(sessionId).orElseThrow().getResourceAgentId()).isEqualTo(id);
        assertThat(messages.countBySessionId(sessionId)).isZero();
        mvc.perform(get("/api/v1/ai/resource-agents/{id}/sessions", id).with(authentication(actor(second))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(sessionId));
        committed(() -> {
            clusters.deleteById(cluster.getId());
            clusters.flush();
            return null;
        });
        mvc.perform(get("/api/v1/ai/chat/sessions/{id}", sessionId).with(authentication(actor(second))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resourceAgent.qualification.resourceState").value("ARCHIVED"))
                .andExpect(jsonPath("$.data.resourceAgent.scope").doesNotExist())
                .andExpect(jsonPath("$.data.resourceAgent.userId").doesNotExist());
        long count = sessions.count();
        assertThatThrownBy(() -> resourceSessions.create(id, "New topic", actor(second), "local"))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThat(sessions.count()).isEqualTo(count);
    }

    @Test void anonymousAgentAndDisabledAccountsCannotUseResourceEndpoints() throws Exception {
        mvc.perform(get("/api/v1/ai/resource-agents/missing")).andExpect(status().is4xxClientError());
        var agent = new UsernamePasswordAuthenticationToken("agent", null,
                List.of(new SimpleGrantedAuthority("ROLE_AGENT")));
        mvc.perform(get("/api/v1/ai/resource-agents/missing").with(authentication(agent)))
                .andExpect(status().is4xxClientError());
        User disabled = account();
        committed(() -> {
            disabled.setStatus(0);
            users.saveAndFlush(disabled);
            return null;
        });
        var denied = mvc.perform(get("/api/v1/ai/resource-agents/missing").with(authentication(actor(disabled))))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(mapper.readTree(denied.getResponse().getContentAsString()).path("code").asInt()).isEqualTo(401);
    }

    @Test void callbackFailureRollsBackFlushedSessionOnSharedTransactionManager() {
        User user = account();
        Cluster cluster = committed(() -> {
            Cluster fixture = new Cluster();
            fixture.setName("resource-rollback-" + UUID.randomUUID());
            return clusters.saveAndFlush(fixture);
        });
        var identity = resources.resolveOrCreate(ResourceType.CLUSTER, cluster.getId().toString(), actor(user), "local");
        String sessionId = "rollback_" + UUID.randomUUID().toString().replace("-", "");
        var failure = new IllegalStateException("synthetic callback failure");
        assertThatThrownBy(() -> resources.withCurrentResource(identity.id(), actor(user), "local", current -> {
            AiChatSession session = new AiChatSession();
            session.setId(sessionId);
            session.setUserId(user.getId());
            session.setResourceAgentId(current.id());
            session.setTitle("Must roll back");
            sessions.saveAndFlush(session);
            assertThat(sessions.existsById(sessionId)).isTrue();
            throw failure;
        })).isSameAs(failure);
        assertThat(sessions.existsById(sessionId)).isFalse();
    }

    @Test void legacyWriterCommitsDirectMessageAndRejectsArchivedHistoryWithoutWriting() {
        User user = account();
        String id = committed(() -> {
            AiChatSession session = new AiChatSession();
            session.setId("legacy_" + UUID.randomUUID().toString().replace("-", ""));
            session.setUserId(user.getId()); session.setTitle("Legacy writer fixture");
            return sessions.saveAndFlush(session).getId();
        });
        legacyWriter.saveMessage(id, "assistant", "ordinary answer", null, null);
        assertThat(messages.countBySessionId(id)).isEqualTo(1);
        assertThat(sessions.findById(id).orElseThrow().getMessageCount()).isEqualTo(1);
        committed(() -> {
            var session = sessions.findByIdForUpdate(id).orElseThrow();
            session.setArchivedAt(java.time.LocalDateTime.now());
            sessions.saveAndFlush(session);
            return null;
        });
        assertThatThrownBy(() -> legacyWriter.saveMessage(id, "assistant", "late answer", null, null))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThat(messages.countBySessionId(id)).isEqualTo(1);
        assertThatThrownBy(() -> legacyWriter.commitBackground(id, session -> {
            throw new AssertionError("fenced background callback admitted");
        })).isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
    }
}
