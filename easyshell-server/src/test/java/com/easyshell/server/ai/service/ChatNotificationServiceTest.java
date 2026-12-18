package com.easyshell.server.ai.service;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatNotificationServiceTest {
    private JdbcTemplate jdbc;
    private ChatNotificationService notifications;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:notify-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE ai_chat_session(id varchar PRIMARY KEY,user_id bigint,title varchar,parent_session_id varchar)");
        jdbc.execute("CREATE TABLE ai_chat_question(id varchar PRIMARY KEY,state varchar)");
        jdbc.execute("CREATE TABLE dispatch_confirmation(id varchar PRIMARY KEY,status varchar,"
                + "pending_task_id varchar,submitted_by bigint)");
        jdbc.execute("CREATE TABLE host_security_scan(ai_session_id varchar,ai_run_id varchar,actor_user_id bigint)");
        jdbc.execute("CREATE TABLE ai_ops_start(session_id varchar PRIMARY KEY,actor_id bigint,incident_id bigint)");
        jdbc.execute("CREATE TABLE ai_ops_incident(session_id varchar UNIQUE,actor_id bigint,id bigint PRIMARY KEY)");
        db.support.ChatNotificationSchema.DDL.forEach(jdbc::execute);
        jdbc.execute("ALTER TABLE ai_chat_notification ADD COLUMN event_json TEXT NULL");
        notifications = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        jdbc.update("INSERT INTO ai_chat_session VALUES('root',1,'Root',NULL),('child',1,'Child','root')");
        notifications.setMetrics(metrics);
    }

    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry metrics =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @Test void typedMonitorNoticeSurvivesReloadWithoutLeakingOrReopeningTheFirstReceipt() {
        var event = NoticeEvent.monitor(true, "db password=hidden", "latency", "NE", -0.02, 0);
        assertThat(notifications.monitorAlert(1L, 23L, "Monitor alert: misleading", "wrong", "edge", event)).isTrue();
        assertThat(jdbc.queryForObject("SELECT event_json FROM ai_chat_notification", String.class))
                .doesNotContain("hidden");
        notifications.markAllRead(1L);
        var reloaded = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        assertThat(reloaded.monitorAlert(1L, 23L, "duplicate", "new", "edge",
                NoticeEvent.monitor(false, "other", "cpu", "GT", 5, 6))).isTrue();
        assertThat(reloaded.list(2L, null, 10)).isEmpty();
        assertThat(reloaded.list(1L, null, 10)).singleElement().satisfies(row -> {
            assertThat(row.requestId()).isEqualTo("monitor-probe:23");
            assertThat(row.state()).isEqualTo("READ");
            assertThat(row.eventCode()).isEqualTo(NoticeEvent.Code.MONITOR_RECOVERED);
            assertThat(row.eventParams()).isEqualTo(new NoticeEvent.Measurement("db password=***", "latency", "NE", -0.02, 0));
        });
    }

    @Test void malformedAndCrossKindMetadataStaysOpaqueWithoutDroppingThePage() {
        String recovery = "{\"eventCode\":\"MONITOR_RECOVERED\",\"eventParams\":null}";
        String repair = "{\"eventCode\":\"OPS_REPAIR_FAILED\",\"eventParams\":{\"taskId\":\"a\"}}";
        int i = 0;
        for (String metadata : java.util.List.of("{", recovery, repair + "{}", "x".repeat(4097),
                repair.replace("FAILED", "FUTURE"), repair.replace("\"a\"", "1"),
                repair.replace("\"a\"", "\"password=secret\""), repair.replace("\"a\"", "\"a\",\"raw\":true"),
                repair.replace("OPS_REPAIR_FAILED", "OPS_APPROVAL_PENDING"))) {
            String id = "ops-" + i++;
            jdbc.update("INSERT INTO ai_chat_notification(id,user_id,kind,title,dedupe_key,event_json) "
                    + "VALUES(?,1,'AI_OPS','AI Ops repair failed',?,?)", id, id, metadata);
        }
        assertThat(notifications.list(1L, null, 20)).hasSize(i).allSatisfy(row -> {
            assertThat(row.eventCode()).isNull();
            assertThat(row.eventParams()).isNull();
        });
    }

    @Test void unsafeDisplayFactsCannotSuppressTheUnderlyingTransition() {
        int i = 0;
        for (var event : java.util.List.of(NoticeEvent.monitor(false, "a".repeat(201), "cpu", "GT", 1, 2),
                NoticeEvent.monitor(false, "probe", "cpu", "INVALID", 1, 2),
                NoticeEvent.monitor(false, "probe", "cpu", "GT", Double.NaN, 2),
                NoticeEvent.monitor(false, "probe", "cpu", "GT", 1, Double.POSITIVE_INFINITY))) {
            assertThat(notifications.monitorAlert(1L, 23L, "title", "detail", "edge-" + i++, event)).isTrue();
        }
        assertThat(notifications.list(1L, null, 10)).hasSize(i).allSatisfy(row -> {
            assertThat(row.eventCode()).isEqualTo(NoticeEvent.Code.MONITOR_FIRING);
            assertThat(row.eventParams()).isNull();
        });
    }

    @Test void operationsOwnNoticesOnlyForLinkedTranscripts() {
        jdbc.update("INSERT INTO ai_chat_session VALUES('ops_incident_1',1,'chat',NULL),('incident',1,'alert',NULL)");
        jdbc.update("INSERT INTO ai_ops_start VALUES('root',1,NULL)");
        jdbc.update("INSERT INTO ai_ops_incident VALUES('incident',1,1)");
        notifications.runFinished("ops_incident_1", "ordinary", "COMPLETED");
        notifications.runFinished("root", "configured", "COMPLETED");
        notifications.runFinished("root", "failed", "FAILED");
        notifications.questionPending(1L, "root", "configure", "question", "Proceed?");
        notifications.runFinished("incident", "alert", "FAILED");
        notifications.questionPending(1L, "incident", "alert", "incident-question", "Proceed?");
        assertThat(notifications.list(1L, null, 20)).extracting(ChatNotificationService.NotificationView::runId)
                .containsExactlyInAnyOrder("ordinary", "failed", "configure");
    }

    @Test void unreadIsPersistentAndCanBeMarkedRead() {
        notifications.runFinished("root", "run-1", "COMPLETED");
        assertThat(notifications.unread(1L, null)).isEqualTo(1);
        var row = notifications.list(1L, null, 20).get(0);
        assertThat(row.kind()).isEqualTo("RUN_COMPLETED");
        assertThat(row.state()).isEqualTo("UNREAD");
        assertThat(notifications.markRead(1L, java.util.List.of(row.id()))).isEqualTo(1);
        assertThat(notifications.unread(1L, null)).isZero();
    }

    @Test void duplicateEventsDoNotCreateDuplicateNotifications() {
        notifications.runFinished("root", "run-1", "COMPLETED");
        notifications.runFinished("root", "run-1", "COMPLETED");
        assertThat(notifications.list(1L, null, 20)).hasSize(1);
    }

    @Test void unreadPagesFindOlderNoticesEvenWhenTheLatestFiftyAreRead() {
        for (int i = 0; i < 62; i++) {
            jdbc.update("INSERT INTO ai_chat_notification(id,user_id,kind,title,state,dedupe_key,created_at) "
                            + "VALUES(?,1,'AI_OPS','Notice',?,?,?)", "item-%02d".formatted(i),
                    i < 12 ? "UNREAD" : "READ", "event-" + i, "2001-10-12 12:00:00.123456");
        }
        assertThat(notifications.list(1L, null, 50)).hasSize(50).allMatch(row -> row.state().equals("READ"));
        var first = notifications.page(1L, null, 10, true, null);
        assertThat(first.items()).hasSize(10);
        assertThat(first.nextCursor()).isNotNull();
        notifications.markRead(1L, java.util.List.of("item-02", "item-07"));
        notifications.runFinished("root", "newer", "COMPLETED");
        var second = notifications.page(1L, null, 10, true, first.nextCursor());
        assertThat(second.items()).extracting(ChatNotificationService.NotificationView::id)
                .containsExactly("item-01", "item-00");
        assertThat(second.nextCursor()).isNull();
        assertThat(notifications.page(2L, null, 10, false, first.nextCursor()).items()).isEmpty();
        assertThatThrownBy(() -> notifications.page(1L, null, 10, true, "bad|cursor"))
                .isInstanceOf(BusinessException.class).hasMessage("INVALID_NOTIFICATION_CURSOR");
    }

    @Test void readingTheInboxKeepsExcludedNoticesAndPendingApprovalsIntact() {
        notifications.runFinished("root", "run-1", "COMPLETED");
        jdbc.update("INSERT INTO dispatch_confirmation VALUES('approval','pending','task_0123456789abcdef',1)");
        notifications.approvalPending(1L, null, "task_0123456789abcdef", "approval", "HIGH", 2);
        notifications.approvalPending(2L, null, "task_aaaaaaaaaaaaaaaa", "other", "HIGH", 2);
        assertThat(notifications.page(1L, "root", 10, true, null).items()).hasSize(1);
        assertThat(notifications.markAllRead(1L, "root")).isOne();
        assertThat(notifications.unread(1L, "root")).isZero();
        assertThat(notifications.unread(1L, null)).isOne();
        assertThat(notifications.unread(2L, null)).isOne();
        assertThat(notifications.page(1L, "root", 10, false, null).items()).singleElement().satisfies(row -> {
            assertThat(row.state()).isEqualTo("READ");
            assertThat(row.requestState()).isEqualTo("pending");
        });
    }

    @Test void approvalDestinationSurvivesReloadAndResolutionStillUsesTheConfirmationId() {
        String taskId = "task_0123456789abcdef";
        jdbc.update("INSERT INTO dispatch_confirmation VALUES('confirmation','pending',?,1)", taskId);
        notifications.approvalPending(1L, null, taskId, "confirmation", "HIGH", 2);
        notifications.approvalPending(1L, null, taskId, "confirmation", "HIGH", 2);

        var reloaded = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        assertThat(reloaded.list(1L, null, 20)).singleElement().satisfies(row -> {
            assertThat(row.requestId()).isEqualTo("confirmation");
            assertThat(row.pendingTaskId()).isEqualTo(taskId);
            assertThat(row.requestState()).isEqualTo("pending");
            assertThat(row.sessionId()).isNull();
            assertThat(row.runId()).isNull();
        });
        jdbc.update("UPDATE dispatch_confirmation SET status='expired' WHERE id='confirmation'");
        reloaded.resolveRequest("confirmation");
        assertThat(reloaded.unread(1L, null)).isZero();
        assertThat(reloaded.list(1L, null, 20)).singleElement().satisfies(row -> {
            assertThat(row.requestState()).isEqualTo("expired");
            assertThat(row.pendingTaskId()).isEqualTo(taskId);
        });
    }

    @Test void unrelatedOrInvalidConfirmationEvidenceCannotSupplyADestination() {
        jdbc.update("INSERT INTO dispatch_confirmation VALUES('foreign','pending','task_0123456789abcdef',2),"
                + "('invalid','pending','task_0123456789abcdef&kind=workflow',1)");
        for (String id : java.util.List.of("foreign", "invalid", "missing")) {
            notifications.approvalPending(1L, null, "task_aaaaaaaaaaaaaaaa", id, "MEDIUM", 1);
        }
        assertThat(notifications.list(1L, null, 20)).hasSize(3).allSatisfy(row -> {
            assertThat(row.pendingTaskId()).isNull();
            if ("foreign".equals(row.requestId())) assertThat(row.requestState()).isNull();
        });
    }

    @Test void scanEvidenceOwnsTheOnlyTerminalNoticeEvenWhenChatCompletesFirst() {
        var runs = new AiChatRuns();
        runs.setNotifications(notifications);
        runs.setEventPublisher(event -> {
            if (event instanceof ChatRunEndedEvent ended) {
                notifications.securityScanLifecycle(1L, ended.sessionId(), 7L,
                        "Partial investigation", "Incomplete evidence", "security:scan:7:partial");
            }
        });
        var finalized = new CompletableFuture<Void>();
        runs.start("root", Flux.empty(), finalized, () -> null,
                runId -> jdbc.update("INSERT INTO host_security_scan VALUES('root',?,1)", runId));
        finalized.complete(null);

        assertThat(notifications.list(1L, null, 20)).singleElement().satisfies(row -> {
            assertThat(row.kind()).isEqualTo("SECURITY_ALERT");
            assertThat(row.requestId()).isEqualTo("security-scan:7");
            assertThat(row.title()).isEqualTo("Partial investigation");
        });
    }

    @Test void suppressionRequiresTheExactScanRunSessionAndActor() {
        jdbc.update("INSERT INTO host_security_scan VALUES('root','scan-run',1),('root','foreign-run',2)");
        notifications.runFinished("root", "scan-run", "FAILED");
        notifications.runFinished("root", "follow-up", "COMPLETED");
        notifications.runFinished("child", "scan-run", "FAILED");
        notifications.runFinished("root", "foreign-run", "FAILED");
        var rows = notifications.list(1L, null, 20);
        assertThat(rows).extracting(ChatNotificationService.NotificationView::runId)
                .containsExactlyInAnyOrder("follow-up", "scan-run", "foreign-run");
        assertThat(rows).filteredOn(row -> "scan-run".equals(row.runId())).singleElement()
                .satisfies(row -> assertThat(row.sessionId()).isEqualTo("child"));
    }

    @Test void securityEventUsesStableDedupe() {
        assertThat(notifications.securityEvent(1L, "root", "主机安全提醒",
                "扫描 #1 部分完成", "security:scan:1:partial")).isTrue();
        assertThat(notifications.securityEvent(1L, "root", "主机安全提醒",
                "扫描 #1 部分完成", "security:scan:1:partial")).isTrue();
        var rows = notifications.list(1L, null, 20);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).kind()).isEqualTo("SECURITY_ALERT");
    }

    @Test void childRunStormsCollapseAndExcludeTheActiveSession() {
        notifications.runFinished("child", "child-run-1", "COMPLETED");
        notifications.runFinished("child", "child-run-2", "COMPLETED");
        var rows = notifications.list(1L, null, 20);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).groupSessionId()).isEqualTo("root");
        assertThat(notifications.unread(1L, "child")).isZero();
        assertThat(notifications.unread(1L, "root")).isEqualTo(1);
    }

    @Test void resolvingAQuestionReadsItsNotification() {
        jdbc.update("INSERT INTO ai_chat_question VALUES('q1','PENDING')");
        notifications.questionPending(1L, "child", "run", "q1", "Proceed?");
        assertThat(notifications.list(1L, null, 20).get(0).requestState()).isEqualTo("PENDING");
        notifications.resolveRequest("q1");
        assertThat(notifications.unread(1L, null)).isZero();
    }

    @Test void resolveFailureIsCountedAndDoesNotEscape() {
        jdbc.execute("DROP TABLE ai_chat_notification");

        notifications.resolveRequest("q1");

        assertThat(metrics.counter("easyshell.ai.notification.failures", "stage", "chat-notification-resolve").count())
                .isEqualTo(1.0);
    }
}
