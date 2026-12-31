package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.ops.repair.AiOpsRepairOutcome;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatNotificationService;
import com.easyshell.server.ai.service.NoticeEvent;
import com.easyshell.server.ai.service.NoticeEvent.Code;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiOpsNotificationsTest {
    private JdbcTemplate jdbc;
    private ChannelMessageRouter router;
    private AiOpsNotifications notices;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", ""));
        router = mock(ChannelMessageRouter.class);
        var secrets = new SensitiveDataFilter();
        notices = new AiOpsNotifications(jdbc, new ChatNotificationService(jdbc, secrets), router,
                mock(SystemConfigRepository.class), secrets);
    }

    @Test
    void duplicateLifecycleEventsDeliverOnceWithTheCorrectDestination() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('ops-session-51',19,'test',0)");
        when(router.pushMessageDetailed(eq("feishu"), anyString()))
                .thenReturn(new ChannelMessageRouter.PushReceipt(PushOutcome.DELIVERED, Map.of()));
        var notice = new AiOpsNotifications.Notice(51, 19, "ops-session-51", new NoticeEvent(Code.OPS_APPROVAL_PENDING, null),
                "request-1", "Approval pending", "Verify the proposed action", List.of("feishu", "feishu"));

        notices.queue(notice);
        notices.queue(notice);
        notices.deliverPending();
        notices.deliverPending();

        verify(router).pushMessageDetailed(eq("feishu"), contains("/ai/chat?session=ops-session-51"));
        assertThat(jdbc.queryForList("SELECT state FROM ai_ops_notice ORDER BY id", String.class))
                .containsExactly("DELIVERED", "DELIVERED");
        assertThat(jdbc.queryForList("SELECT request_id FROM ai_chat_notification", String.class))
                .containsExactly("ai-ops-wait:51");
    }

    @Test
    void aQuestionProjectedBeforeDeletionCannotRecreateAChatLink() {
        var candidate = new AiOpsNotifications.Notice(51, 19, "deleted", new NoticeEvent(Code.OPS_QUESTION_PENDING, null),
                "question", "Question", "Pending answer", List.of("feishu"));
        notices.queue(candidate);
        assertThat(jdbc.queryForList("SELECT id FROM ai_ops_notice", Long.class)).isEmpty();
    }

    @Test
    void interruptedExternalPushIsNotReplayedAndInAppResultStillArrives() {
        notices.queue(new AiOpsNotifications.Notice(52, 19, "ops-session-52", new NoticeEvent(Code.OPS_REPAIR_VERIFIED, null),
                "verified", "Verified recovery", "Fresh measurement passed", List.of("feishu")));
        jdbc.update("UPDATE ai_ops_notice SET state='SENDING',claimed_at=? WHERE channel='feishu'",
                LocalDateTime.now(ZoneOffset.UTC).minusHours(1));

        notices.deliverPending();
        notices.deliverPending();

        verifyNoInteractions(router);
        assertThat(jdbc.queryForObject("SELECT state FROM ai_ops_notice WHERE channel='feishu'", String.class))
                .isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForList("SELECT request_id FROM ai_chat_notification", String.class))
                .containsExactly("ai-ops:52");
    }

    @Test
    void disablingVerifiedNoticesKeepsWaitingFailedAndUnknownEventsInAppExactlyOnce() {
        jdbc.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES('session',19,'test',0)");
        jdbc.update("""
                INSERT INTO ai_ops_plan(id,actor_id,version,name,definition_json,enabled)
                VALUES(17,19,1,'test','{"notifyCompleted":false,"notifyChannels":[]}',TRUE)
                """);
        jdbc.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    agent_id,generation,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(53,17,1,1,1,19,'fixture','FIRING','host',1,'session','{}','{}','{}',NOW(),NOW())
                """);
        var expires = LocalDateTime.now(ZoneOffset.UTC).plusDays(2);
        jdbc.update("""
                INSERT INTO ai_chat_question(id,session_id,request_type,question_text,schema_json,state,expires_at)
                VALUES('question','session','ASK','test','{}','PENDING',?)
                """, expires);
        jdbc.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,wait_ref,
                    pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES('wait','session',19,'run','MAIN','RISK_CONFIRMATION','request','call','test','WAITING','test',?)
                """, expires);
        jdbc.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,created_at,expires_at)
                VALUES('approval','request',19,'fixture','ai_ops','shell','','[]','',30,'test','HIGH','pending',NOW(),?)
                """, expires);
        jdbc.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status)
                VALUES('session',17,1,53,19,'FAILED')
                """);
        jdbc.update("""
                INSERT INTO ai_chat_run_snapshot(run_id,session_id,status,oldest_sequence,latest_sequence,
                    content,content_truncated,events_json,finished) VALUES('run','session','INTERRUPTED',1,0,'',FALSE,'[]',TRUE)
                """);
        var projection = new AiOpsNoticeProjection(jdbc, new ObjectMapper(), notices);
        for (int i = 0; i < 2; i++) {
            projection.projectWaiting();
            projection.projectRepairOutcome(new AiOpsRepairOutcome(17, 53, 21, 19, "session", "t1",
                    AiOpsRepairOutcome.State.UNKNOWN));
            projection.projectRepairOutcome(new AiOpsRepairOutcome(17, 53, 22, 19, "session", "t2",
                    AiOpsRepairOutcome.State.FAILED));
            notices.deliverPending();
        }
        assertThat(jdbc.queryForList("SELECT notice_type FROM ai_ops_notice", String.class))
                .containsExactlyInAnyOrder("APPROVAL", "QUESTION", "UNKNOWN", "FAILED", "FAILED", "FAILED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_notice WHERE channel='inapp' AND state='DELIVERED'",
                Integer.class)).isEqualTo(6);
        var chat = new ChatNotificationService(jdbc, new SensitiveDataFilter());
        assertThat(chat.list(19L, null, 10)).extracting(ChatNotificationService.NotificationView::eventCode)
                .containsExactlyInAnyOrder(Code.OPS_APPROVAL_PENDING, Code.OPS_QUESTION_PENDING,
                        Code.OPS_REPAIR_UNKNOWN, Code.OPS_REPAIR_FAILED, Code.OPS_START_FAILED, Code.OPS_INVESTIGATION_INTERRUPTED);
        assertThat(chat.list(19L, "session", 10)).isEmpty();
        assertThat(chat.list(20L, null, 10)).isEmpty();
        verifyNoInteractions(router);
    }

    @Test
    void verifiedRecoveryIsSilentByDefaultButCanBeEnabledPerPlan() {
        jdbc.update("""
                INSERT INTO ai_ops_plan (id,actor_id,version,name,definition_json,enabled)
                VALUES (17,19,1,'Notification test',?,TRUE)
                """, "{\"notifyCompleted\":false,\"notifyChannels\":[]}");
        var projection = new AiOpsNoticeProjection(jdbc, new ObjectMapper(), notices);
        var verified = new AiOpsRepairOutcome(17, 53, 21, 19, "ops-session-53", "task-21",
                AiOpsRepairOutcome.State.VERIFIED);
        projection.projectRepairOutcome(verified);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_ops_notice", Integer.class)).isZero();

        projection.projectRepairOutcome(new AiOpsRepairOutcome(17, 53, 20, 19, "ops-session-53", "task-20",
                AiOpsRepairOutcome.State.NOT_VERIFIED));
        jdbc.update("UPDATE ai_ops_plan SET definition_json=? WHERE id=17", "{\"notifyCompleted\":true}");
        projection.projectRepairOutcome(verified);
        jdbc.update("UPDATE ai_ops_notice SET title='AI Ops needs your answer',body='Task: other'");
        var secrets = new SensitiveDataFilter();
        var restarted = new AiOpsNotifications(jdbc, new ChatNotificationService(jdbc, secrets), router,
                mock(SystemConfigRepository.class), secrets);
        restarted.deliverPending();

        assertThat(jdbc.queryForList("SELECT notice_type FROM ai_ops_notice ORDER BY id", String.class))
                .containsExactly("FAILED", "COMPLETED");
        var chat = new ChatNotificationService(jdbc, secrets);
        var inbox = chat.list(19L, null, 10);
        assertThat(inbox).extracting(ChatNotificationService.NotificationView::eventCode,
                        ChatNotificationService.NotificationView::eventParams)
                .containsExactlyInAnyOrder(tuple(Code.OPS_REPAIR_NOT_VERIFIED, new NoticeEvent.Repair("task-20")),
                        tuple(Code.OPS_REPAIR_VERIFIED, new NoticeEvent.Repair("task-21")));
        chat.markAllRead(19L);
        jdbc.update("UPDATE ai_ops_notice SET state='SENDING',claimed_at=?", LocalDateTime.now(ZoneOffset.UTC).minusHours(1));
        restarted.deliverPending();
        assertThat(chat.list(19L, null, 10)).hasSize(2).allMatch(row -> "READ".equals(row.state()));
    }

    @Test
    void missingDamagedOrIncompatibleMetadataCannotRedirectOrBlockPendingNotices() {
        for (int i = 1; i <= 4; i++) {
            notices.queue(new AiOpsNotifications.Notice(i, 19, "session", new NoticeEvent(Code.OPS_START_FAILED, null),
                    "failure", "AI Ops is awaiting approval", "Task: 123", List.of()));
        }
        jdbc.update("UPDATE ai_ops_notice SET event_json=NULL WHERE incident_id=1");
        jdbc.update("UPDATE ai_ops_notice SET event_json='{' WHERE incident_id=2");
        jdbc.update("UPDATE ai_ops_notice SET event_json=? WHERE incident_id=3",
                new NoticeEvent(Code.OPS_APPROVAL_PENDING, null).encode("AI_OPS", new SensitiveDataFilter()));
        notices.deliverPending();
        var inbox = new ChatNotificationService(jdbc, new SensitiveDataFilter()).list(19L, null, 10);
        assertThat(inbox).hasSize(4).allSatisfy(row -> {
            assertThat(row.requestId()).startsWith("ai-ops:");
            assertThat(row.eventCode()).isEqualTo("ai-ops:4".equals(row.requestId()) ? Code.OPS_START_FAILED : null);
            assertThat(row.eventParams()).isNull();
        });
    }
}
