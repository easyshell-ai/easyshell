package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunRepository;
import com.easyshell.server.ai.service.stream.JdbcChatRunStore;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SubagentReportDeliveryTest {
    private final DriverManagerDataSource db = new DriverManagerDataSource(
            TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(db);
    private final ObjectMapper json = new ObjectMapper();
    private final JdbcChatRunStore store = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, transactions);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final AiChatQueueRepository queue = new AiChatQueueRepository(jdbc);
    private final AiChatRuns runs = mock(AiChatRuns.class);
    private final SessionDeliveryGate gate = new SessionDeliveryGate(runs, queue);
    private final SubagentTerminalNotificationService notifications = service(gate);

    private SubagentTerminalNotificationService service(SessionDeliveryGate deliveryGate) {
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0));
        return new SubagentTerminalNotificationService(jdbc, sessions, queue, deliveryGate, filter, json, transactions);
    }

    @BeforeEach void setUp() {
        jdbc.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(7,'one','x','USER',1),(8,'two','x','USER',1)");
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,agent_name,title,message_count)
                VALUES('parent',7,NULL,NULL,'root',0),('child',7,'parent','worker','check',0),
                      ('grandchild',7,'child','worker','nested check',0)
                """);
        var mapper = BeanPropertyRowMapper.newInstance(AiChatSession.class);
        when(sessions.findById(anyString())).thenAnswer(call -> jdbc.query(
                "SELECT * FROM ai_chat_session WHERE id=?", mapper, call.getArgument(0, String.class)).stream().findFirst());
    }

    @AfterEach void close() { jdbc.execute("SHUTDOWN"); }

    @Test
    void reportCannotBorrowAnotherOperatorsSettingsOrStartToolsWhenQueued() throws Exception {
        when(runs.acceptsSteer("parent")).thenReturn(true);
        SteerRunFixture.start(jdbc, "parent", "other-run", 8L);
        when(runs.deliverySource("parent")).thenReturn(new AiChatRuns.DeliverySource("other-run",
                new AiChatRuns.DeliverySettings("other-provider", "other-model", List.of("foreign-target"),
                        "BUILD", "other-agent", true)));
        notifications.recordAndDeliver("parent", "child", "child-run", 7L, "local", "worker",
                "check", "COMPLETED", "report");
        var saved = notifications.findByChildRunId("child-run").orElseThrow();
        var row = queue.find(saved.queueItemId(), 7L).orElseThrow();
        assertThat(row.delivery()).isEqualTo("queue");
        assertThat(row.requestJson()).doesNotContain("other-provider", "other-model", "other-agent", "foreign-target");
        assertThat(json.readTree(row.requestJson()).required("enableTools").booleanValue()).isFalse();
    }

    @Test void terminalAndOutboxRollBackTogetherOnInsertFailureOrRollbackOnly() {
        var active = snapshot("child", "child-run", "RUNNING", false);
        var terminal = snapshot("child", "child-run", "COMPLETED", true);
        store.save(active);
        Runnable report = () -> notifications.recordForChildSession("child", "child-run", "COMPLETED", "report", 7L, "local");
        jdbc.execute("ALTER TABLE ai_chat_subagent_notification ADD CONSTRAINT reject_report CHECK (user_id<>7)");
        assertThatThrownBy(() -> store.saveTerminal(terminal, report)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.find("child-run")).contains(active);
        assertThat(notifications.findByChildRunId("child-run")).isEmpty();
        jdbc.execute("ALTER TABLE ai_chat_subagent_notification DROP CONSTRAINT reject_report");

        assertThatThrownBy(() -> store.saveTerminal(terminal, () -> {
            report.run();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> tx.setRollbackOnly());
        })).isInstanceOf(IllegalStateException.class);
        assertThat(store.find("child-run")).contains(active);
        assertThat(notifications.findByChildRunId("child-run")).isEmpty();
        assertThat(queue.list(7, "parent")).isEmpty();

        var outcome = mock(Runnable.class);
        assertThatThrownBy(() -> store.saveTerminal(snapshot("grandchild", "child-run", "COMPLETED", true), outcome))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.find("child-run")).contains(active);
        assertThatThrownBy(() -> store.saveTerminal(active, outcome)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.saveTerminal(new ChatRunRecord(active.snapshot(), true), outcome))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(outcome);
    }

    @Test void exactRetryAfterLostCommitAcknowledgementKeepsOneAdmissionAndRejectsConflicts() {
        var terminal = snapshot("child", "child-run", "COMPLETED", true);
        var lost = new IllegalStateException("lost commit acknowledgement");
        var unacknowledged = new JdbcChatRunStore(new ChatRunRepository(jdbc), json, transactions) {
            @Override public void saveTerminal(ChatRunRecord record, Runnable recordOutcome) {
                super.saveTerminal(record, recordOutcome);
                throw lost;
            }
        };
        var receipt = new AtomicReference<String>();
        Runnable report = () -> receipt.set(notifications.record("parent", "child", "child-run", 7, "local",
                "worker", "check", "COMPLETED", "report"));
        assertThatThrownBy(() -> unacknowledged.saveTerminal(terminal, report)).isSameAs(lost);
        assertThat(store.find("child-run")).contains(terminal);
        var first = notifications.findByChildRunId("child-run").orElseThrow();
        assertThat(first.state()).isEqualTo("PENDING");
        assertThat(first.notificationId()).isEqualTo(receipt.getAndSet(null));
        assertThat(queue.list(7, "parent")).isEmpty();
        assertThat(notifications.replayPending()).isOne();

        store.saveTerminal(terminal, report);
        assertThat(receipt.get()).isEqualTo(first.notificationId());
        assertThat(notifications.deliverPending(receipt.get())).isFalse();
        assertThatThrownBy(() -> store.saveTerminal(terminal, () -> notifications.record("parent", "child",
                "child-run", 7, "local", "worker", "check", "FAILED", "report")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> notifications.recordAndDeliver("parent", "child", "child-run", 7, "local",
                "worker", "check", "COMPLETED", "changed")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> notifications.recordAndDeliver("child", "grandchild", "child-run", 7, "local",
                "worker", "check", "COMPLETED", "report")).isInstanceOf(IllegalStateException.class);
        var delivered = notifications.findByChildRunId("child-run").orElseThrow();
        assertThat(delivered.notificationId()).isEqualTo(first.notificationId());
        assertThat(delivered.terminalStatus()).isEqualTo("COMPLETED");
        assertThat(delivered.resultBody()).isEqualTo("report");
        assertThat(queue.list(7, null)).extracting(AiChatQueueRepository.Row::id).containsExactly(delivered.queueItemId());
    }

    @Test void deliveryRequestedDuringRecordingOnlyRunsAfterCommit() {
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            notifications.recordAndDeliverForChildSession("child", "rolled-back", "CANCELLED", "", 7L, "local");
            status.setRollbackOnly();
        });
        assertThat(notifications.findByChildRunId("rolled-back")).isEmpty();
        verifyNoInteractions(runs);
        tx.executeWithoutResult(status -> {
            notifications.recordAndDeliverForChildSession("child", "committed", "CANCELLED", "", 7L, "local");
            assertThat(notifications.findByChildRunId("committed").orElseThrow().state()).isEqualTo("PENDING");
            verifyNoInteractions(runs);
        });
        assertThat(notifications.findByChildRunId("committed").orElseThrow().state()).isEqualTo("DELIVERED");
        assertThat(queue.list(7, "parent")).hasSize(1);
    }

    @Test void nestedReportSurvivesGateOutageAndRestartsIntoOnlyTheDirectParentsQueue() {
        SteerRunFixture.start(jdbc, "child", "parent-run", 7L);
        when(runs.acceptsSteer("child")).thenReturn(true);
        var unavailable = mock(SessionDeliveryGate.class);
        when(unavailable.evaluateLocked("child")).thenThrow(new TransientDataAccessResourceException("offline"));
        var beforeRestart = service(unavailable);
        store.saveTerminal(snapshot("grandchild", "resumed-run", "FAILED", true),
                () -> beforeRestart.recordForChildSession("grandchild", "resumed-run", "FAILED", "report", 7L, "local"));
        assertThat(beforeRestart.replayPending()).isZero();
        var pending = beforeRestart.findByChildRunId("resumed-run").orElseThrow();
        assertThat(pending.state()).isEqualTo("PENDING");
        assertThat(queue.list(7, null)).isEmpty();

        var restarted = service(gate);
        assertThat(restarted.replayPending()).isOne();
        assertThat(restarted.replayPending()).isZero();
        assertThat(restarted.deliverPending(pending.notificationId())).isFalse();
        var admitted = restarted.findByChildRunId("resumed-run").orElseThrow();
        assertThat(admitted.state()).isEqualTo("DELIVERED");
        assertThat(admitted.parentSessionId()).isEqualTo("child");
        var item = queue.find(admitted.queueItemId(), 7).orElseThrow();
        assertThat(item.sessionId()).isEqualTo("child");
        assertThat(item.delivery()).isEqualTo(AiChatQueueRepository.DELIVERY_QUEUE);
        assertThat(item.state()).isEqualTo("PENDING");
        assertThat(queue.reportContext(item)).contains(SubagentTerminalNotificationService.renderSyntheticMessage(admitted));
        assertThat(queue.list(7, null)).hasSize(1);
        assertThat(queue.list(7, "child", true)).isEmpty();
    }

    @Test void replayRechecksLineageActorAndScopeWithoutAssumingRootOwnership() {
        jdbc.update("""
                INSERT INTO resource_ai_agent(id,resource_type,resource_id,resource_generation,display_name,template_key,created_at)
                VALUES('other','HOST','server',1,'server','resource-host',CURRENT_TIMESTAMP)
                """);
        jdbc.update("""
                INSERT INTO ai_chat_session(id,user_id,parent_session_id,title,message_count,resource_agent_id)
                VALUES('bound',7,'child','bound',0,'other'),('shared',8,NULL,'root',0,NULL),('delegated',7,'shared','check',0,NULL)
                """);
        notifications.record("parent", "grandchild", "indirect", 7, "local", "worker", "check", "FAILED", "report");
        notifications.record("parent", "child", "wrong-actor", 8, "local", "worker", "check", "FAILED", "report");
        notifications.record("child", "bound", "wrong-scope", 7, "local", "worker", "check", "FAILED", "report");
        assertThat(notifications.replayPending()).isZero();
        for (String id : List.of("indirect", "wrong-actor", "wrong-scope")) {
            assertThat(notifications.findByChildRunId(id).orElseThrow().state()).isEqualTo("DISCARDED");
        }
        assertThat(queue.list(7, null)).isEmpty();
        assertThat(queue.list(8, null)).isEmpty();
        notifications.recordAndDeliver("shared", "delegated", "shared-run", 7, "local", "worker", "check", "FAILED", "report");
        assertThat(queue.list(7, "shared")).hasSize(1);
        assertThat(queue.list(8, "shared")).isEmpty();
    }

    private ChatRunRecord snapshot(String session, String run, String status, boolean finished) {
        return new ChatRunRecord(new AiChatRuns.Snapshot(run, session, status, 1, 0,
                finished ? "report" : "", false, List.of(), "PERSISTENT"), finished);
    }
}
