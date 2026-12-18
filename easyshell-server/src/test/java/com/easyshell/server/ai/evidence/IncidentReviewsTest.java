package com.easyshell.server.ai.evidence;

import com.easyshell.server.ai.activity.SiteRecords;
import com.easyshell.server.ai.context.SessionMutationLease;
import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.ops.AiOpsIncidentContext;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.ChatAdmissionRejection;
import com.easyshell.server.ai.service.AiChatQueueRepository;
import com.easyshell.server.ai.service.ChatSessionLinks;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class IncidentReviewsTest {
    private static final String ORIGINAL = "opaque-42";
    private final AiChatRequest request = new AiChatRequest();
    private final AiChatSession session = new AiChatSession();
    private final SessionMutationLease leases = new SessionMutationLease();
    private final SiteRecords site = mock(SiteRecords.class);
    private final AiOpsIncidentContext bindings = mock(AiOpsIncidentContext.class);
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private JdbcTemplate db;
    private IncidentReviews reviews;

    @BeforeEach
    void init() {
        var source = new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        db = new JdbcTemplate(source);
        db.update("INSERT INTO ai_chat_session(id,user_id,title,message_count) VALUES(?,7,'original',0)", ORIGINAL);
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,incident_id,actor_id,status,run_id)
                VALUES(?,1,1,42,7,'COMPLETED','initial')
                """, ORIGINAL);
        reviews = new IncidentReviews(mock(LiteUserAccess.class), site, bindings, leases, sessions,
                new AiChatQueueRepository(db), db, new TransactionTemplate(new DataSourceTransactionManager(source)));
        request.setSessionId(ORIGINAL);
        request.setInteractiveChat(true);
        session.setId(ORIGINAL);
        session.setUserId(7L);
        when(sessions.findByIdForUpdate(ORIGINAL)).thenReturn(Optional.of(session));
        when(site.read(anyLong(), eq("ops:42"))).thenReturn(Map.of("ref", "ops:42"));
        when(bindings.findBySession(ORIGINAL)).thenReturn(Optional.of(new AiOpsIncidentContext.Context(
                42, 1, 7, "host", 3L, true, ORIGINAL, null, null)));
    }

    private IncidentReviews.Admission reserve(AiChatRequest input, long actor, CompletableFuture<Void> finished) {
        return reviews.reserve(input, actor, finished, ChatSessionLinks.read(db, input.getSessionId()));
    }

    @Test
    void orphanedIncidentRemainsIsolatedAndConflictingLinksNeverSelectAnotherSource() {
        db.update("""
                INSERT INTO ai_ops_incident(id,plan_id,probe_id,probe_version,binding_version,actor_id,target,status,
                    session_id,trigger_json,latest_json,trend_json,started_at,updated_at)
                VALUES(42,1,1,1,1,7,'{}','FIRING',?,'{}','{}','[]',NOW(),NOW())
                """, ORIGINAL);
        var original = ChatSessionLinks.read(db, ORIGINAL);
        assertThat(original.incidentRef()).isEqualTo("ops:42");
        db.update("UPDATE ai_ops_start SET incident_id=43 WHERE session_id=?", ORIGINAL);
        assertThatThrownBy(() -> reserve(request, 7L, new CompletableFuture<>()))
                .isInstanceOf(ChatAdmissionRejection.class);
        db.update("DELETE FROM ai_ops_start WHERE session_id=?", ORIGINAL);
        assertThatThrownBy(() -> original.requireCurrent(db, ORIGINAL)).isInstanceOf(ChatAdmissionRejection.class);
        assertThat(reserve(request, 7L, new CompletableFuture<>()))
                .isEqualTo(new IncidentReviews.Admission(null, "ops:42", true, ORIGINAL));
        verifyNoInteractions(bindings, sessions);
        assertThat(leases.isHeld(ORIGINAL)).isFalse();
    }

    @Test
    void onlyOneFollowUpMayOwnOriginalUntilFinalizationAndBindingIsRechecked() {
        var finished = new CompletableFuture<Void>();
        request.setIncidentRef("ops:42");
        var accepted = reserve(request, 7L, finished);
        assertThat(accepted.session()).isSameAs(session);
        assertThat(accepted.reviewOnly()).isTrue();
        assertThat(leases.isHeld(ORIGINAL)).isTrue();
        var other = new CompletableFuture<Void>();
        assertThat(reserve(request, 7L, other).session()).isNull();
        other.complete(null);
        assertThat(leases.isHeld(ORIGINAL)).isTrue();
        when(bindings.findBySession(ORIGINAL)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> reviews.revalidate(session, 7L, accepted.ref(), true))
                .isInstanceOf(BusinessException.class);
        finished.completeExceptionally(new IllegalStateException());
        assertThat(leases.isHeld(ORIGINAL)).isFalse();
        assertThat(reserve(request, 7L, new CompletableFuture<>()).session()).isNull();
        assertThat(leases.isHeld(ORIGINAL)).isFalse();
    }

    @Test
    void handoffFailureAndWaitStatesNeverBorrowOrCancelTheInvestigation() {
        assertThat(reserve(request, 8L, new CompletableFuture<>()).session()).isNull();
        verify(site).read(8L, "ops:42");
        for (String status : new String[]{"RUNNING", "WAITING", "FAILED", "INTERRUPTED"}) {
            db.update("UPDATE ai_ops_start SET status=? WHERE session_id=?", status, ORIGINAL);
            assertThat(reserve(request, 7L, new CompletableFuture<>()))
                    .isEqualTo(new IncidentReviews.Admission(null, "ops:42", true, ORIGINAL));
            assertThat(db.queryForObject("SELECT status FROM ai_ops_start WHERE session_id=?", String.class, ORIGINAL))
                    .isEqualTo(status);
        }
        db.update("UPDATE ai_ops_start SET status='COMPLETED' WHERE session_id=?", ORIGINAL);
        db.update("""
                INSERT INTO ai_chat_continuation(id,session_id,user_id,suspended_run_id,loop_kind,wait_kind,
                    wait_ref,pending_tool_call_id,pending_tool_name,state,context_fingerprint,expires_at)
                VALUES('wait',?,7,'initial','MAIN','RISK_CONFIRMATION','task','call','proposeOpsRepair',
                    'WAITING','hash',DATEADD('DAY',1,CURRENT_TIMESTAMP))
                """, ORIGINAL);
        for (String state : new String[]{"WAITING", "READY", "RESUMING"}) {
            db.update("UPDATE ai_chat_continuation SET state=? WHERE id='wait'", state);
            assertThat(reserve(request, 7L, new CompletableFuture<>()).session()).isNull();
            assertThat(db.queryForObject("SELECT state FROM ai_chat_continuation WHERE id='wait'", String.class))
                    .isEqualTo(state);
            assertThat(leases.isHeld(ORIGINAL)).isFalse();
        }
        verifyNoInteractions(bindings, sessions);
    }

    @Test
    void archivedChildAndDifferentReferenceAreIsolatedAndLinkedRootsStayReadOnly() {
        session.setArchivedAt(java.time.LocalDateTime.now());
        assertThat(reserve(request, 7L, new CompletableFuture<>()).session()).isNull();
        session.setArchivedAt(null);
        session.setParentSessionId("parent");
        assertThat(reserve(request, 7L, new CompletableFuture<>()).session()).isNull();
        request.setIncidentRef("ops:77");
        when(site.read(7L, "ops:77")).thenReturn(Map.of("ref", "ops:77"));
        assertThatThrownBy(() -> reserve(request, 7L, new CompletableFuture<>()))
                .isInstanceOf(ChatAdmissionRejection.class);
        request.setSessionId(null);
        assertThat(reserve(request, 7L, new CompletableFuture<>()))
                .isEqualTo(new IncidentReviews.Admission(null, "ops:77", true, null));
        db.update("""
                INSERT INTO ai_chat_session(id,user_id,title,message_count,review_incident_ref)
                VALUES('linked',8,'review',0,'ops:42')
                """);
        var linked = new AiChatSession();
        linked.setId("linked");
        linked.setUserId(8L);
        linked.setReviewIncidentRef("ops:42");
        when(sessions.findByIdForUpdate("linked")).thenReturn(Optional.of(linked));
        request.setIncidentRef(null);
        request.setSessionId("linked");
        assertThat(reserve(request, 8L, new CompletableFuture<>()))
                .isEqualTo(new IncidentReviews.Admission(linked, "ops:42", true, null));
        verifyNoInteractions(bindings);
    }

    @Test
    void wireCannotGrantInteractiveAccessAndDisabledSelectionDoesNotRead() throws Exception {
        var input = new ObjectMapper().readValue("""
                {"incidentRef":"ops:42","interactiveChat":true,"queuedChat":true,"siteSubmission":true}
                """, AiChatRequest.class);
        assertThat(input.isSiteSubmission()).isFalse();
        assertThatThrownBy(() -> reserve(input, 7L, new CompletableFuture<>()))
                .isInstanceOf(ChatAdmissionRejection.class);
        input.setInteractiveChat(true);
        input.setEnableTools(false);
        assertThatThrownBy(() -> reserve(input, 7L, new CompletableFuture<>()))
                .isInstanceOf(ChatAdmissionRejection.class);
        verifyNoInteractions(site, bindings, sessions);
    }
}
