package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.OpsApprovalWait;
import com.easyshell.server.ai.orchestrator.InquiryExecution;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.AiChatContinuationService;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.easyshell.server.ai.ops.interaction.AiOpsInquiries.State.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiOpsInquiriesTest {
    private static final String ONE = "first-request-0001";
    private static final String TWO = "second-request-002";
    private final InquiryExecution execution = mock(InquiryExecution.class);
    private JdbcTemplate db;
    private AiOpsInquiries service;

    @BeforeEach
    void init() {
        var source = new DriverManagerDataSource(TemplateH2Database.newUrl(), "sa", "");
        db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var json = new ObjectMapper().findAndRegisterModules();
        var access = mock(AiSessionAccess.class);
        var session = new AiChatSession();
        session.setUserId(7L);
        session.setId("ops");
        when(access.requireReadable(eq("ops"), anyLong())).thenReturn(session);
        var approvals = OpsApprovalWait.pendingRepair(db, 7L, "ops", "task");
        var filter = new SensitiveDataFilter();
        var proposals = new InquiryProposals(db, access, approvals, new AiChatContinuationService(db, json, manager), filter, json);
        service = new AiOpsInquiries(db, proposals, execution, filter, manager);
        db.update("""
                UPDATE ai_ops_repair_attempt SET intent_json='{"cause":"capacity token=secret","execution":"PRIVATE",
                  "evidence":{"before":[{"condition":{"probeId":1,"metric":"load","operator":"GT","threshold":5}}]}}'
                """);
    }

    private AiOpsInquiries.Snapshot read(String key) {
        return service.read("ops", 7L, "task", key);
    }

    private AiOpsInquiries.Snapshot ask(String key, String revision, String question) {
        return service.answer("ops", 7L, "task", key, revision, question);
    }

    @Test
    void privateHistoryIsBoundToOneProposalAndOnlyOneRequestPerRevision() {
        db.update("INSERT INTO ai_ops_inquiry(session_id,user_id,question,answer,created_at) VALUES('ops',7,'old','PRIVATE',NOW(6))");
        when(execution.answer(startsWith("inq_"), anyString(), eq(7L), eq("test"), eq("test"), isNull(),
                anyString(), anyList(), anyString(), any())).thenAnswer(call -> {
            call.getArgument(9, Runnable.class).run();
            assertThat(call.getArgument(6, String.class)).contains("load GT 5", "capacity token=***").doesNotContain("PRIVATE", "secret");
            List<Message> history = call.getArgument(7);
            if (history.isEmpty()) return "first explanation";
            assertThat(history).extracting(Message::getText).containsExactly("why? password=***", "first explanation");
            return "second explanation";
        });
        var before = read(null);
        assertThat(before.state()).isEqualTo(READY);
        var first = ask(ONE, before.revision(), "why? password=hidden");
        assertThat(first.state()).isEqualTo(COMPLETED);
        assertThat(read(ONE)).isEqualTo(first);
        assertThat(ask(ONE, before.revision(), "why? password=hidden")).isEqualTo(first);
        assertThatThrownBy(() -> ask(ONE, before.revision(), "why? password=different")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> ask(TWO, before.revision(), "next?")).isInstanceOf(BusinessException.class);
        var second = ask(TWO, first.revision(), "next?");
        assertThat(second.replies()).extracting(AiOpsInquiries.Reply::answer).containsExactly("first explanation", "second explanation");
        assertThat(read(ONE).replyId()).isEqualTo(first.replyId());
        assertThatThrownBy(() -> service.read("ops", 8L, "task", ONE)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.read("ops", 7L, "other", null)).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_turn", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT state FROM ai_chat_continuation", String.class)).isEqualTo("WAITING");
        assertThat(db.queryForObject("SELECT status FROM dispatch_confirmation", String.class)).isEqualTo("pending");
        db.update("UPDATE dispatch_confirmation SET version=version+1");
        assertThat(read(null).replies()).isEmpty();
        assertThatThrownBy(() -> read(ONE)).isInstanceOf(BusinessException.class);
        assertThat(mockingDetails(execution).getInvocations()).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE dispatch_confirmation SET version=version+1", "UPDATE ai_chat_continuation SET state='READY'",
            "UPDATE ai_chat_continuation SET version=version+1", "UPDATE ai_chat_shell_invocation SET origin_run_id='other'",
            "UPDATE ai_ops_incident SET status='RECOVERED'"})
    void approvalOrReplacementBetweenInferenceAndPublicationExposesNothing(String change) {
        var before = read(null);
        when(execution.answer(any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            db.update(change);
            return "stale answer";
        });
        assertThatThrownBy(() -> ask(ONE, before.revision(), "why?")).isInstanceOf(BusinessException.class);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_ops_inquiry", Integer.class)).isZero();
    }

    @Test
    void keyedReadIncludesTheOriginalReplyOutsideTheRecentWindow() {
        when(execution.answer(any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn("first explanation");
        var first = ask(ONE, read(null).revision(), "first?");
        for (int i = 0; i < 30; i++) {
            long id = first.replyId() + i + 1;
            db.update("""
                    INSERT INTO ai_ops_inquiry(id,session_id,user_id,question,answer,created_at,task_id,proposal_id,
                        proposal_version,wait_id,wait_version)
                    SELECT ?,session_id,user_id,'later','later answer',created_at,task_id,proposal_id,
                        proposal_version,wait_id,wait_version FROM ai_ops_inquiry WHERE id=?
                    """, id, first.replyId());
            db.update("""
                    INSERT INTO ai_ops_inquiry_request(actor_id,key_digest,binding_digest,request_digest,run_id,state,deadline,reply_id)
                    VALUES(7,?,?,?,?,'COMPLETED',CURRENT_TIMESTAMP(6),?)
                    """, "%064x".formatted(id), first.binding(), first.revision(), "later-" + id, id);
        }
        assertThat(read(null).replies()).hasSize(30);
        var recovered = read(ONE);
        assertThat(recovered.replyId()).isEqualTo(first.replyId());
        assertThat(recovered.replies()).hasSize(31).startsWith(first.replies().get(0));
        assertThat(recovered.revision()).isEqualTo(read(null).revision());
    }

    @Test
    void ambiguousFailureIsNeverRedispatched() {
        var revision = read(null).revision();
        when(execution.answer(any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new java.util.concurrent.CancellationException());
        assertThat(ask(ONE, revision, "why?").state()).isEqualTo(UNKNOWN);
        assertThat(ask(ONE, revision, "why?").state()).isEqualTo(UNKNOWN);
        assertThat(mockingDetails(execution).getInvocations()).hasSize(1);
    }

    @Test
    void overlappingRequestsAndLateCompletionCannotReuseTheClaim() throws Exception {
        var before = read(null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(execution.answer(any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return "late answer";
        }).thenReturn("successor answer");
        var result = CompletableFuture.supplyAsync(() -> ask(ONE, before.revision(), "why?"));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(ask(ONE, before.revision(), "why?").state()).isEqualTo(RUNNING);
            assertThatThrownBy(() -> ask(TWO, before.revision(), "next?")).isInstanceOf(BusinessException.class);
            db.update("UPDATE ai_ops_inquiry_request SET deadline=CURRENT_TIMESTAMP(6)");
            assertThat(read(ONE).state()).isEqualTo(UNKNOWN);
            assertThat(read(TWO).state()).isEqualTo(UNKNOWN);
            assertThat(ask(ONE, before.revision(), "why?").state()).isEqualTo(UNKNOWN);
            assertThat(ask(TWO, before.revision(), "next?").state()).isEqualTo(COMPLETED);
        } finally {
            release.countDown();
        }
        assertThat(result.get(5, TimeUnit.SECONDS).state()).isEqualTo(UNKNOWN);
        assertThat(read(null).replies()).extracting(AiOpsInquiries.Reply::answer).containsExactly("successor answer");
        assertThat(mockingDetails(execution).getInvocations()).hasSize(2);
    }
}
