package com.easyshell.server.workflow.engine;

import com.easyshell.server.model.entity.Workflow;
import com.easyshell.server.model.entity.WorkflowRun;
import com.easyshell.server.model.entity.WorkflowVersion;
import com.easyshell.server.repository.WorkflowRepository;
import com.easyshell.server.repository.WorkflowRunRepository;
import com.easyshell.server.repository.WorkflowVersionRepository;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import com.easyshell.server.workflow.WorkflowTestUsers;
import com.easyshell.server.workflow.properties.WorkflowProperties;
import com.easyshell.server.workflow.service.WorkflowRunProvenanceService;
import com.easyshell.server.workflow.service.WorkflowRunService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkflowRunAdmissionH2Test {
    private static final List<String> ACTIVE = List.of("running", "waiting");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000");
        registry.add("spring.datasource.url", () -> url);
    }

    @Autowired private WorkflowRunRepository runs;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final WorkflowProperties properties = new WorkflowProperties();
    private final WorkflowEngine engine = mock(WorkflowEngine.class);
    private final ConcurrentLinkedQueue<String> drives = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void seedOccupiedSlots() {
        jdbc.update("DELETE FROM workflow_run");
        seed("running", "running", LocalDateTime.now(), false);
        seed("waiting", "waiting", LocalDateTime.now(), false);
        doAnswer(call -> {
            WorkflowRun run = call.getArgument(0);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(status(run.getId())).isEqualTo("running");
            drives.add(run.getId());
            return null;
        }).when(engine).submitDrive(any());
    }

    @Test
    void twoSubmissionsOnSeparateConnectionsCannotBothTakeTheLastSlot() throws Exception {
        var firstLocked = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondSession = new AtomicInteger();
        var firstService = service(holdingAdmission(firstLocked, releaseFirst));
        var secondService = service(observedAdmission(secondSession));
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> submit(firstService, 1, "first"));
            awaitLatch(firstLocked);
            var second = workers.submit(() -> submit(secondService, 2, "second"));
            awaitBlockedSession(secondSession);
            releaseFirst.countDown();

            WorkflowRun started = first.get(5, TimeUnit.SECONDS);
            WorkflowRun queued = second.get(5, TimeUnit.SECONDS);
            assertThat(started.getStatus()).isEqualTo("running");
            assertThat(queued.getStatus()).isEqualTo("queued");
            assertThat(status(queued.getId())).isEqualTo("queued");
            assertThat(runs.countByStatusIn(ACTIVE)).isEqualTo(3);
            assertThat(runs.countByStatusIn(List.of("pending"))).isZero();
            assertThat(submit(secondService, 2, "second").getId()).isEqualTo(queued.getId());
            assertThat(drives).containsExactly(started.getId());
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void scannersShareTheLastSlotAndDrainOldestFirstWithoutPassingCancelledRuns() throws Exception {
        LocalDateTime old = LocalDateTime.now().minusMinutes(2);
        seed("cancelled-first", "queued", old, true);
        seed("a-newer", "queued", old.plusSeconds(2), false);
        seed("z-oldest", "queued", old.plusSeconds(1), false);
        WorkflowRun newcomer = submit(service(admission(jdbc)), 1, "newcomer");
        assertThat(newcomer.getStatus()).isEqualTo("queued");

        var firstLocked = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var secondSession = new AtomicInteger();
        var submissionSession = new AtomicInteger();
        var first = new WorkflowPendingWakeupScanner(runs, engine, properties, holdingAdmission(firstLocked, releaseFirst));
        var second = new WorkflowPendingWakeupScanner(runs, engine, properties, observedAdmission(secondSession));
        var competingService = service(observedAdmission(submissionSession));
        var workers = Executors.newFixedThreadPool(3);
        try {
            var firstPass = workers.submit(first::scanOnce);
            awaitLatch(firstLocked);
            var secondPass = workers.submit(second::scanOnce);
            var competingSubmission = workers.submit(() -> submit(competingService, 2, "competing"));
            awaitBlockedSession(secondSession);
            awaitBlockedSession(submissionSession);
            releaseFirst.countDown();
            firstPass.get(5, TimeUnit.SECONDS);
            secondPass.get(5, TimeUnit.SECONDS);
            assertThat(competingSubmission.get(5, TimeUnit.SECONDS).getStatus()).isEqualTo("queued");

            assertThat(runs.countByStatusIn(ACTIVE)).isEqualTo(3);
            assertThat(drives).containsExactly("z-oldest");
            assertThat(status("a-newer")).isEqualTo("queued");
            jdbc.update("UPDATE workflow_run SET status = 'succeeded' WHERE id = 'z-oldest'");
            second.scanOnce();
            assertThat(drives).containsExactly("z-oldest", "a-newer");
            assertThat(status(newcomer.getId())).isEqualTo("queued");
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private WorkflowRunAdmission holdingAdmission(CountDownLatch locked, CountDownLatch release) {
        return admission(new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType) {
                T row = super.queryForObject(sql, requiredType);
                locked.countDown();
                awaitLatch(release);
                return row;
            }
        });
    }

    private WorkflowRunAdmission observedAdmission(AtomicInteger session) {
        return admission(new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public <T> T queryForObject(String sql, Class<T> requiredType) {
                session.set(super.queryForObject("SELECT SESSION_ID()", Integer.class));
                return super.queryForObject(sql, requiredType);
            }
        });
    }

    private WorkflowRunAdmission admission(JdbcTemplate connection) {
        return new WorkflowRunAdmission(connection, runs, properties, transactions);
    }

    private void awaitBlockedSession(AtomicInteger session) {
        await().atMost(Duration.ofSeconds(5)).until(() -> session.get() > 0 && jdbc.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ? AND BLOCKER_ID IS NOT NULL",
                Integer.class, session.get()) == 1);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private WorkflowRunService service(WorkflowRunAdmission admission) {
        var workflows = mock(WorkflowRepository.class);
        when(workflows.findById(any())).thenReturn(Optional.of(new Workflow()));
        var versions = mock(WorkflowVersionRepository.class);
        var version = new WorkflowVersion();
        version.setIsValid(true);
        version.setVersion(1);
        version.setDefinitionJson("{\"nodes\":[],\"edges\":[]}");
        when(versions.findByIdAndWorkflowId(any(), any())).thenReturn(Optional.of(version));
        var service = new WorkflowRunService(workflows, versions, runs, engine, mock(AuditLogService.class),
                properties, new ObjectMapper(), admission);
        ReflectionTestUtils.setField(service, "provenanceService", mock(WorkflowRunProvenanceService.class));
        return WorkflowTestUsers.active(service);
    }

    private static WorkflowRun submit(WorkflowRunService service, long workflowId, String key) {
        return service.startRun(workflowId, workflowId, Map.of(), 42L, key, "manual");
    }

    private void seed(String id, String status, LocalDateTime createdAt, boolean cancelRequested) {
        jdbc.update("""
                INSERT INTO workflow_run (id, workflow_id, version_id, version_no, trigger_type, status,
                                          created_at, cancel_requested)
                VALUES (?, 99, 99, 1, 'manual', ?, ?, ?)
                """, id, status, createdAt, cancelRequested);
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT status FROM workflow_run WHERE id = ?", String.class, id);
    }
}
