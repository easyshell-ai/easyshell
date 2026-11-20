package com.easyshell.server.workflow.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.WorkflowDraftTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.common.exception.WorkflowVersionConflictException;
import com.easyshell.server.model.dto.WorkflowCreateRequest;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.repository.UserRepository;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.workflow.controller.WorkflowAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real H2/JPA transactions and production draft CAS; no workflow engine, agent or Redis required. */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.jpa.show-sql=false",
        "spring.flyway.enabled=true", "spring.flyway.locations=classpath:db/migration"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class WorkflowDraftApplicationServiceTransactionTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = "jdbc:h2:mem:draft_application_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;LOCK_TIMEOUT=10000";
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.datasource.driver-class-name", () -> "org.h2.Driver");
    }

    @Autowired WorkflowRepository workflows;
    @Autowired WorkflowVersionRepository versions;
    @Autowired UserRepository users;
    @Autowired AiChatSessionRepository sessions;
    @Autowired PlatformTransactionManager transactionManager;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private WorkflowDraftApplicationService application;
    private AuditLogService audit;
    private AiToolContext context;
    private jakarta.validation.ValidatorFactory validators;

    @BeforeEach
    void fixture() {
        var user = new User();
        user.setUsername("draft_" + UUID.randomUUID());
        user.setPassword("unused-fixture-password");
        user = users.saveAndFlush(user);
        var session = new AiChatSession();
        session.setId(UUID.randomUUID().toString());
        session.setTitle("Draft fixture");
        session.setUserId(user.getId());
        sessions.saveAndFlush(session);
        context = new AiToolContext(user.getId(), "127.0.0.1", session.getId(), new AiToolContext.Global());
        LiteUserAccess activeUsers = new LiteUserAccess(users);
        audit = mock(AuditLogService.class);
        var access = new WorkflowAccess(workflows, null, audit);
        ReflectionTestUtils.setField(access, "users", activeUsers);
        var definitions = new WorkflowDefinitionService(workflows, versions, null, null, null, null,
                audit, mapper, transactionManager);
        validators = Validation.buildDefaultValidatorFactory();
        application = new WorkflowDraftApplicationService(definitions, access, activeUsers,
                new AiSessionAccess(sessions, activeUsers), validators.getValidator(), mapper,
                new SensitiveDataFilter(), transactionManager);
    }

    @AfterEach
    void closeValidator() {
        validators.close();
    }

    @Test
    void creationAndFirstDraftCommitTogetherAndParserFailureLeavesNoWorkflow() throws Exception {
        long before = workflows.count();
        long versionsBefore = versions.count();
        assertThatThrownBy(() -> application.create(context, metadata(), mapper.readTree("{\"unknown\":1}"), null))
                .isInstanceOf(com.easyshell.server.common.exception.BusinessException.class);
        assertThat(workflows.count()).isEqualTo(before);
        assertThat(versions.count()).isEqualTo(versionsBefore);
        var rejected = new WorkflowDraftTool(application).forContext(context)
                .createWorkflowDraft(metadata(), mapper.readTree("{\"unknown\":1}"), null);
        assertThat(rejected.status()).isEqualTo(WorkflowDraftApplicationService.Status.INVALID);
        assertThat(rejected.resourceRef()).isNull();
        assertThat(workflows.count()).isEqualTo(before);
        assertThat(versions.count()).isEqualTo(versionsBefore);

        var result = application.create(context, metadata(), definition("first"), null);
        assertThat(result.status()).isEqualTo(WorkflowDraftApplicationService.Status.SUCCEEDED);
        Long id = Long.valueOf(result.resourceRef().id());
        assertThat(workflows.findById(id).orElseThrow().getCurrentVersionId()).isNull();
        assertThat(workflows.findById(id).orElseThrow().getStatus()).isEqualTo("draft");
        assertThat(versions.findFirstByWorkflowIdAndIsValidFalseOrderByVersionDesc(id)).isPresent();
        assertThat(result.data().path("baseVersion").asInt()).isZero();
        assertThat(result.data().path("draftId").asText()).isEqualTo(result.resourceRef().versionId());
        assertThat(result.data().path("definitionSha256").asText()).hasSize(64);
        assertThat(result.data().path("definition").path("nodes").size()).isEqualTo(1);
    }

    @Test
    void auditDeliveryFailureAfterCommitPreservesSuccessfulCallbackAndCommittedRows() throws Exception {
        long workflowCount = workflows.count();
        long versionCount = versions.count();
        doThrow(new IllegalStateException("private audit delivery diagnostic"))
                .when(audit).log(any(), any(), eq("WORKFLOW_UPDATE"), any(), any(), any(), any(), any());
        var result = new WorkflowDraftTool(application).forContext(context)
                .createWorkflowDraft(metadata(), definition("committed"), null);
        assertThat(result.status()).isEqualTo(WorkflowDraftApplicationService.Status.SUCCEEDED);
        assertThat(result.resourceRef()).isNotNull();
        assertThat(result.toString()).doesNotContain("private audit delivery diagnostic");
        assertThat(workflows.count()).isEqualTo(workflowCount + 1);
        assertThat(versions.count()).isEqualTo(versionCount + 1);
        Long workflowId = Long.valueOf(result.resourceRef().id());
        Long draftId = Long.valueOf(result.resourceRef().versionId());
        assertThat(workflows.findById(workflowId)).isPresent();
        assertThat(versions.findByIdAndWorkflowId(draftId, workflowId)).isPresent();
        assertThat(result.data().path("draftId").asLong()).isEqualTo(draftId);
        verify(audit).log(any(), any(), eq("WORKFLOW_UPDATE"), any(), any(), any(), any(), any());
    }

    @Test
    void twoConcurrentWritersWithSameSnapshotCommitExactlyOneRevision() throws Exception {
        var created = application.create(context, metadata(), definition("initial"), null);
        long workflowId = Long.parseLong(created.resourceRef().id());
        long draftId = Long.parseLong(created.resourceRef().versionId());
        int baseVersion = created.data().path("baseVersion").asInt();
        String hash = created.data().path("definitionSha256").asText();
        JsonNode next = definition("changed");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<String> writer = () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start timeout");
            try {
                application.save(context, workflowId, next, null, false, draftId, baseVersion, hash);
                return "saved";
            } catch (WorkflowVersionConflictException conflict) {
                return "conflict";
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(writer);
            var second = executor.submit(writer);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(java.util.List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("saved", "conflict");
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
        assertThat(versions.findById(draftId).orElseThrow().getBaseVersion()).isEqualTo(baseVersion + 1);
        assertThat(versions.findByWorkflowIdOrderByVersionDesc(workflowId)).hasSize(1);
    }

    @Test
    void realSessionBindingArchivedStateAndDisabledAccountAreRecheckedAfterBindingTool() throws Exception {
        var tool = new WorkflowDraftTool(application).forContext(context);
        var session = sessions.findById(context.sessionId()).orElseThrow();
        session.setArchivedAt(java.time.LocalDateTime.now());
        sessions.saveAndFlush(session);
        assertThat(tool.createWorkflowDraft(metadata(), definition("archived-denied"), null).resourceRef()).isNull();
        session.setArchivedAt(null);
        sessions.saveAndFlush(session);
        session.setResourceAgentId("bound-resource");
        sessions.saveAndFlush(session);
        assertThat(tool.readWorkflow(1L, null).resourceRef()).isNull();
        var user = users.findById(context.userId()).orElseThrow();
        user.setStatus(0);
        users.saveAndFlush(user);
        assertThat(tool.readWorkflow(1L, null).status()).isEqualTo(WorkflowDraftApplicationService.Status.FORBIDDEN);
    }

    private WorkflowCreateRequest metadata() {
        var request = new WorkflowCreateRequest();
        request.setName("Draft " + UUID.randomUUID());
        return request;
    }

    private JsonNode definition(String name) throws Exception {
        return mapper.readTree("{\"schemaVersion\":1,\"nodes\":[{\"key\":\"w\",\"type\":\"wait\",\"name\":\""
                + name + "\",\"config\":{\"seconds\":1}}],\"edges\":[]}");
    }
}
