package com.easyshell.server.ai.ops.interaction;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.service.ChatModelFactory;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiOpsInquiriesTest {
    private final AiSessionAccess access = mock(AiSessionAccess.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ChatResponse reply = new ChatResponse(List.of(new Generation(new AssistantMessage("Explanation"))));
    private JdbcTemplate db;
    private AiOpsInquiries service;

    @BeforeEach
    void init() {
        db = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        var session = new AiChatSession();
        session.setUserId(7L);
        session.setId("ops");
        when(access.requireReadable(eq("ops"), anyLong())).thenReturn(session);
        var models = mock(ChatModelFactory.class);
        when(models.getChatModel("provider", "model")).thenReturn(model);
        var filter = mock(SensitiveDataFilter.class);
        when(filter.filter(anyString())).thenAnswer(call -> call.getArgument(0, String.class).replace("MASK_ME", "***"));
        service = new AiOpsInquiries(db, access, models, filter, new ObjectMapper());
        db.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,
                    agent_id,generation,status,session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(42,1,1,1,1,7,'target','host',1,'FIRING','ops','{}','{}','[]',NOW(6),NOW(6))
                """);
        db.update("""
                INSERT INTO task(id,name,status,created_by,source,timeout_seconds,approval_status,script_content)
                VALUES('task','repair',6,7,'ai_ops',60,'pending','PRIVATE')
                """);
        db.update("""
                INSERT INTO dispatch_confirmation(id,pending_task_id,submitted_by,submitted_username,source,script_type,
                    final_script,targets_json,script_preview,timeout_seconds,intent_hmac,risk_level,status,
                    created_at,expires_at,version)
                VALUES('proposal','task',7,'user','ai_ops','shell','PRIVATE','PRIVATE','PRIVATE',60,'hmac','HIGH',
                    'pending',NOW(6),DATEADD('DAY',1,NOW(6)),3)
                """);
        db.update("""
                INSERT INTO ai_ops_repair_attempt(incident_id,invocation_id,plan_id,session_id,actor_id,agent_id,
                    generation,scope_revision,state,intent_json,before_json,pending_task_id)
                VALUES(42,'invocation',1,'ops',7,'host',1,'revision','PENDING',
                    '{"cause":"capacity MASK_ME","execution":"PRIVATE","evidence":{"before":[{"condition":{
                        "probeId":1,"metric":"load","operator":"GT","threshold":5},"sourceKey":"PRIVATE"}]}}',
                    'PRIVATE','task')
                """);
        db.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at,payload_json)
                VALUES('wait','ops',7,'main','MAIN','RISK_CONFIRMATION','task','call','proposeOpsRepair','WAITING',
                    'hash',DATEADD('DAY',1,NOW(6)),'{"provider":"provider","model":"model","messages":["PRIVATE"]}')
                """);
    }

    @Test
    void explanationsAreToolFreeAndOnlyVisibleForThisOperatorsExactPendingProposal() {
        db.update("""
                INSERT INTO ai_ops_inquiry(session_id,user_id,question,answer,created_at)
                VALUES('ops',7,'legacy','PRIVATE',NOW(6))
                """);
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            var prompt = call.getArgument(0, Prompt.class);
            assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks()).isEmpty();
            assertThat(prompt.getContents()).contains("capacity ***", "load GT 5", "HIGH")
                    .doesNotContain("PRIVATE", "MASK_ME");
            return reply;
        });
        var first = service.answer("ops", 7L, "What changes? MASK_ME", "task");
        var second = service.answer("ops", 7L, "What if rejected?", "task");
        assertThat(first.proposalId()).isEqualTo("proposal");
        assertThat(first.proposalVersion()).isEqualTo(3);
        assertThat(first.question()).endsWith("***");
        assertThat(service.list("ops", 7L, "task")).containsExactly(first, second);
        assertThatThrownBy(() -> service.list("ops", 8L, "task")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.answer("ops", 8L, "why?", "task")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.list("ops", 7L, "different")).isInstanceOf(BusinessException.class);
        verify(model, times(2)).call(any(Prompt.class));
        assertThat(db.queryForObject("SELECT state FROM ai_chat_continuation WHERE id='wait'", String.class))
                .isEqualTo("WAITING");
        assertThat(db.queryForObject("SELECT status FROM dispatch_confirmation WHERE id='proposal'", String.class))
                .isEqualTo("pending");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_chat_turn WHERE session_id='ops'", Integer.class)).isZero();
        db.update("UPDATE dispatch_confirmation SET version=4 WHERE id='proposal'");
        assertThat(service.list("ops", 7L)).isEmpty();
        service.answer("ops", 7L, "new proposal", "task");
        db.update("UPDATE ai_chat_continuation SET version=version+1 WHERE id='wait'");
        assertThat(service.list("ops", 7L)).isEmpty();
    }

    @Test
    void proposalReplacementOrApprovalDuringGenerationCannotPublishStaleAnswers() {
        when(model.call(any(Prompt.class))).thenAnswer(call -> {
            db.update("UPDATE dispatch_confirmation SET version=version+1 WHERE id='proposal'");
            return reply;
        }).thenAnswer(call -> {
            db.update("UPDATE ai_chat_continuation SET state='READY',version=version+1 WHERE id='wait'");
            return reply;
        });
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> service.answer("ops", 7L, "why?", "task"))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM ai_ops_inquiry WHERE session_id='ops'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT state FROM ai_chat_continuation WHERE id='wait'", String.class))
                .isEqualTo("READY");
        assertThatThrownBy(() -> service.list("ops", 7L)).isInstanceOf(BusinessException.class);
    }
}
