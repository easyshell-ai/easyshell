package com.easyshell.server.ai.context;

import com.easyshell.server.ai.attachment.AttachmentService;
import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.model.vo.AiChatMessageVO.TaskOrigin;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.support.TemplateH2Database;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.*;
import static com.easyshell.server.ai.context.AiMessageContextRepository.*;
import static com.easyshell.server.ai.context.AiMessageContextRequests.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiMessageContextServiceTest {
    final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    final AiSessionAccess access = mock(AiSessionAccess.class);
    final AiMessageContextRepository store = mock(AiMessageContextRepository.class);
    final SessionMutationLease leases = new SessionMutationLease();
    final AuditLogService audit = mock(AuditLogService.class);
    final AttachmentService attachments = mock(AttachmentService.class);
    final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    final AiMessageContextService service = new AiMessageContextService(sessions, messages, access,
            store, leases, audit, attachments, transactions);
    final AiChatSession source = new AiChatSession();
    final State state = new State("source", 0, null, null, null, null);

    @BeforeEach void setup() {
        source.setId("source"); source.setUserId(1L); source.setTitle("History");
        source.setWorkspaceClusterId(91L); source.setResourceAgentId("retired-resource");
        when(sessions.findByIdForUpdate("source")).thenReturn(Optional.of(source));
        when(access.requireReadable("source", 2L)).thenReturn(source);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(store.state("source")).thenReturn(Optional.of(state));
    }

    @Test void launchDisplayUsesStoredOriginAndCapturedObjectiveOnlyEvenForSharedHistory() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource(
                TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", ""));
        db.update("INSERT INTO sys_user(id,username,password,role,status) VALUES(81,'owner','unused','USER',1)");
        db.update("INSERT INTO ai_chat_session(id,user_id,title,provider,message_count) VALUES('source',81,'plan','test',2)");
        db.update("INSERT INTO ai_ops_plan(id,actor_id,name,definition_json,version,enabled) VALUES(12,81,'plan','{}',3,TRUE)");
        db.update("""
                INSERT INTO ai_ops_start(session_id,plan_id,plan_version,actor_id,run_id,status,trigger_kind,requested_by)
                VALUES('source',12,2,81,'run','RUNNING','MANUAL_RUN',81)
                """);
        db.update("""
                INSERT INTO ai_chat_input(session_id,run_id,execution_user_id,requested_by,input_kind,delivery,source_ref,message_id)
                VALUES('source','run',81,81,'OPS_MANUAL','DIRECT','12',7),
                      ('source','follow-up',81,81,'CHAT','DIRECT',NULL,8)
                """);
        var views = new AiMessageContextService(sessions, messages, access, new AiMessageContextRepository(db),
                leases, audit, attachments, transactions);
        String envelope = """
                {"start":{"action":"CONFIGURE_EXISTING_PLAN","trigger":"MANUAL_RUN","planId":12,"planVersion":2},
                 "scope":{"hosts":[{"id":"internal","generation":3}]},
                 "input":{"kind":"TASK_START","objective":"@record:ops:42"}}
                """;
        var launch = message(7, "user");
        launch.setContent(envelope);
        var human = message(8, "user");
        human.setContent(envelope);
        when(messages.findBySessionIdOrderByCreatedAtAsc("source")).thenReturn(List.of(launch, human));
        db.update("INSERT INTO ai_chat_message(id,session_id,role,content) VALUES(7,'source','user',?),(8,'source','user',?)", envelope, envelope);
        when(messages.findAllById(List.of(7L, 8L))).thenReturn(List.of(launch, human));
        var history = views.activeMessageViews("source", 2L);
        assertEquals(TaskOrigin.OPS_MANUAL, history.get(0).getTaskOrigin());
        assertEquals("background", history.get(0).getRole());
        assertEquals("@record:ops:42", history.get(0).getContent());
        assertNull(history.get(1).getTaskOrigin());
        assertEquals("user", history.get(1).getRole());
        assertEquals(envelope, history.get(1).getContent());
        assertEquals(envelope, views.activeMessages("source", 2L).get(0).getContent());
        launch.setContent(envelope + "{}");
        assertEquals("", views.read("source", 2L).activeMessages().get(0).getContent());
        launch.setContent(envelope);
        db.update("UPDATE ai_chat_input SET execution_user_id=82 WHERE message_id=7");
        var mismatched = views.read("source", 2L).activeMessages().get(0);
        assertEquals(TaskOrigin.UNKNOWN, mismatched.getTaskOrigin());
        assertEquals("", mismatched.getContent());
    }

    @Test void activeMessagesKeepAttachmentSourceInsteadOfPretendingTheyBelongToFork() {
        var original = message(7, "user");
        when(store.state("fork")).thenReturn(Optional.of(new State("fork", 0, null, "source", 7L, "THROUGH")));
        when(store.entries("fork", 0)).thenReturn(List.of(new Entry("source", 7)));
        when(store.window("fork", 0L, null, null, 51)).thenReturn(List.of(new ChatHistoryWindow.Row(new Entry("source", 7), 0L)));
        when(messages.findAllById(List.of(7L))).thenReturn(List.of(original));
        assertSame(original, service.activeMessages("fork", 2L).get(0));
        assertEquals("source", service.activeMessages("fork", 2L).get(0).getSessionId());
        var presentation = service.read("fork", 2L).activeMessages().get(0);
        assertEquals("fork", presentation.getSessionId());
        assertEquals("source", presentation.getSourceSessionId());
        verify(attachments).metadataForMessages("source", List.of(7L), 2L);
        verify(access, atLeastOnce()).requireReadableSources(List.of("source"), 2L);
        verifyNoInteractions(audit);
    }

    @Test void managedContextNeverRecoversExcludedOrUnidentifiedTerminalRun() {
        when(store.entries("source", 0)).thenReturn(List.of(new Entry("source", 1)));
        when(messages.findAllById(List.of(1L))).thenReturn(List.of(message(1, "user")));
        var excluded = service.page("source", 2L, null, 50, null, 9L);
        assertTrue(excluded.managed());
        assertEquals(AiMessageContextService.AssistantState.ABSENT, excluded.assistantState());
        assertNull(service.page("source", 2L, null, 50, null, null).assistantState());
    }

    @Test void deleteClearsOnlyOwnContextAndRejectsExternalReferences() {
        service.deleteContextLocked("source");
        verify(store).deleteContext("source");
        when(store.hasRetainedHistory("source")).thenReturn(true);
        assertThrows(BusinessException.class, () -> service.deleteContextLocked("source"));
        verify(store, times(1)).deleteContext("source");
    }

    @Test void revertPreservesSourceRowsAndRecordsSynchronousAudit() {
        var u = message(1, "user"); var a = message(2, "assistant"); var next = message(3, "user");
        var all = List.of(new Entry("source", 1), new Entry("source", 2), new Entry("source", 3));
        when(store.entries("source", 0)).thenReturn(all);
        when(messages.findAllById(List.of(1L, 2L, 3L))).thenReturn(List.of(u, a, next));
        var changed = new State("source", 1, 0L, null, null, null);
        when(store.advance(state, all.subList(0, 2), 0L, 2, "REVERT")).thenReturn(changed);
        when(store.entries("source", 1)).thenReturn(all.subList(0, 2));
        when(store.window("source", 1L, null, null, 51)).thenReturn(List.of(
                new ChatHistoryWindow.Row(all.get(1), 1L), new ChatHistoryWindow.Row(all.get(0), 0L)));
        when(store.window("source", 0L, 1L, null, 50)).thenReturn(List.of(new ChatHistoryWindow.Row(all.get(2), 2L)));
        when(messages.findAllById(List.of(1L, 2L))).thenReturn(List.of(u, a));
        when(messages.findAllById(List.of(3L))).thenReturn(List.of(next));
        var result = service.revert("source", new RevertRequest(3, 0), 2L, "ip");
        assertEquals(2, result.activeMessages().size());
        assertEquals(3L, result.revertedMessages().get(0).getId());
        assertFalse(result.externalOperationsReverted());
        verify(audit).logSync(eq(2L), isNull(), eq("AI_CHAT_CONTEXT_REVERT"), anyString(), eq("source"),
                contains("externalOperationsReverted=false"), eq("ip"), eq("success"));
        verify(messages, never()).deleteBySessionId(anyString());
        verify(transactions).commit(any());
    }

    @Test void restoreUsesSavedRevisionAndClearsRestorePointer() {
        var reverted = new State("source", 4, 2L, null, null, null);
        when(store.state("source")).thenReturn(Optional.of(reverted));
        when(store.entries("source", 2)).thenReturn(List.of());
        when(store.advance(reverted, List.of(), null, 2, "RESTORE"))
                .thenReturn(new State("source", 5, null, null, null, null));
        assertFalse(service.restore("source", new RevisionRequest(4), 2L, "ip").canRestore());
        verify(store).advance(reverted, List.of(), null, 2, "RESTORE");
    }

    @Test void commitFinalizesRevertWithoutRestoringOrDeletingHistory() {
        var u = message(1, "user");
        var reverted = new State("source", 4, 2L, null, null, null);
        var active = List.of(new Entry("source", 1));
        when(store.state("source")).thenReturn(Optional.of(reverted));
        when(store.entries("source", 4)).thenReturn(active);
        when(store.window("source", 5L, null, null, 51)).thenReturn(List.of(new ChatHistoryWindow.Row(active.get(0), 0L)));
        when(messages.findAllById(List.of(1L))).thenReturn(List.of(u));
        when(store.advance(reverted, active, null, 2, "COMMIT"))
                .thenReturn(new State("source", 5, null, null, null, null));
        var result = service.commit("source", new RevisionRequest(4), 2L, "ip");
        assertFalse(result.canRestore());
        assertEquals(1, result.activeMessages().size());
        verify(store).advance(reverted, active, null, 2, "COMMIT");
        verify(audit).logSync(eq(2L), isNull(), eq("AI_CHAT_CONTEXT_COMMIT"), anyString(), eq("source"),
                contains("committedRevision=2"), eq("ip"), eq("success"));
        verify(messages, never()).deleteBySessionId(anyString());
    }

    @Test void commitWithoutRevertedContextIsRejected() {
        assertThrows(BusinessException.class,
                () -> service.commit("source", new RevisionRequest(0), 2L, "ip"));
        verify(store, never()).advance(any(), anyList(), any(), anyLong(), eq("COMMIT"));
    }

    @Test void forkCreatesUserRootAndCopiesHistoryReferencesWithOriginalResourceConstraint() {
        source.setTitlePending(true);
        var u = message(1, "user"); var a = message(2, "assistant");
        var refs = List.of(new Entry("source", 1), new Entry("source", 2));
        when(store.entries("source", 0)).thenReturn(refs);
        when(messages.findAllById(List.of(1L, 2L))).thenReturn(List.of(u, a));
        var result = service.fork("source", new ForkRequest(2, Boundary.THROUGH, 0),
                "fork-idempotency-123", 2L, "ip");
        var captor = org.mockito.ArgumentCaptor.forClass(AiChatSession.class);
        verify(sessions).saveAndFlush(captor.capture());
        var branch = captor.getValue();
        assertTrue(branch.isTitlePending());
        assertNull(branch.getParentSessionId()); assertNull(branch.getAgentName());
        assertEquals(2L, branch.getUserId());
        assertEquals(91L, branch.getWorkspaceClusterId());
        assertEquals("retired-resource", branch.getResourceAgentId());
        assertEquals("source", result.branchSourceSessionId());
        verify(store).initialize(any(State.class), eq(refs), eq(2L), eq("FORK"));
        verifyNoInteractions(attachments);
        verify(messages, never()).save(any());
    }

    @Test void runningChildAndStaleRevisionAreRejectedBeforeMutation() {
        try (var run = leases.acquire("source")) {
            assertThrows(BusinessException.class, () -> service.restore("source", new RevisionRequest(0), 2L, "ip"));
        }
        when(store.hasUnfinishedRun("source")).thenReturn(true);
        assertThrows(BusinessException.class, () -> service.restore("source", new RevisionRequest(0), 2L, "ip"));
        when(store.hasUnfinishedRun("source")).thenReturn(false);
        source.setParentSessionId("real-agent-parent");
        assertThrows(BusinessException.class, () -> service.restore("source", new RevisionRequest(0), 2L, "ip"));
        source.setParentSessionId(null);
        assertThrows(BusinessException.class, () -> service.restore("source", new RevisionRequest(77), 2L, "ip"));
        verify(store, never()).advance(any(), anyList(), any(), anyLong(), anyString());
        verifyNoInteractions(audit);
    }

    @Test void auditFailureRollsBackTransactionAndReleasesLease() {
        var saved = new State("source", 1, 0L, null, null, null);
        when(store.state("source")).thenReturn(Optional.of(saved));
        when(store.advance(saved, List.of(), null, 2, "RESTORE"))
                .thenReturn(new State("source", 2, null, null, null, null));
        doThrow(new IllegalStateException("audit failed")).when(audit).logSync(anyLong(), isNull(), anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString());
        assertThrows(IllegalStateException.class, () -> service.restore("source", new RevisionRequest(1), 2L, "ip"));
        verify(transactions).rollback(any());
        assertFalse(leases.isHeld("source"));
    }

    @Test void appendUsesActiveProjectionAndInvalidatesRestoreWithoutResurrectingSuffix() {
        var saved = new State("source", 1, 0L, null, null, null);
        var newMessage = message(5, "user");
        when(store.state("source")).thenReturn(Optional.of(saved));
        when(messages.findById(5L)).thenReturn(Optional.of(newMessage));
        try (var run = leases.acquire("source")) { service.appendLocked("source", 5L); }
        verify(store).append(saved, 5L, 1L);
        verify(store, never()).entries(anyString(), anyLong());
    }

    @Test void ordinarySessionAppendDoesNotInitializeOrCopyContextHistory() {
        when(store.state("source")).thenReturn(Optional.empty());
        when(messages.findById(5L)).thenReturn(Optional.of(message(5, "user")));
        try (var run = leases.acquire("source")) { service.appendLocked("source", 5L); }
        verify(store, never()).initialize(any(), anyList(), anyLong(), anyString());
        verify(store, never()).append(any(), anyLong(), anyLong());
        verify(store, never()).advance(any(), anyList(), any(), anyLong(), anyString());
        verify(messages, never()).findBySessionIdOrderByCreatedAtAsc(anyString());
    }

    @Test void missingUnsafeAndTaskBoundariesCannotProducePartialTurns() {
        var user = message(1, "user");
        var assistant = message(2, "assistant");
        assistant.setToolCallId("unfinished");
        var inputs = List.of(new Entry("source", 1), new Entry("source", 2));
        when(store.entries("source", 0)).thenReturn(inputs);
        when(messages.findAllById(List.of(1L, 2L))).thenReturn(List.of(user, assistant));
        for (long id : List.of(2L, 99L)) {
            assertThrows(BusinessException.class, () -> service.revert("source", new RevertRequest(id, 0), 2L, "ip"));
        }
        for (var request : List.of(new ForkRequest(1, Boundary.THROUGH, 0), new ForkRequest(2, Boundary.THROUGH, 0),
                new ForkRequest(2, Boundary.BEFORE, 0))) {
            assertThrows(BusinessException.class, () -> service.fork("source", request, "fork-idempotency-123", 2L, "ip"));
        }
        when(store.launches(List.of(inputs.get(0)))).thenReturn(Map.of(inputs.get(0), new Launch(TaskOrigin.UNKNOWN, 0, 0, null)));
        assertThrows(BusinessException.class, () -> service.revert("source", new RevertRequest(1, 0), 2L, "ip"));
        assertThrows(BusinessException.class, () -> service.fork("source", new ForkRequest(1, Boundary.BEFORE, 0),
                "fork-idempotency-123", 2L, "ip"));
        verify(store, never()).advance(any(), anyList(), any(), anyLong(), anyString());
        verify(sessions, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    @Test void forkReplayReturnsOriginalReceiptAndConflictingPayloadCannotCreateSecondBranch() {
        String key = "fork-idempotency-123";
        String requestDigest;
        try {
            requestDigest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest("source:2:THROUGH:0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        when(store.forkKey(eq(2L), anyString())).thenReturn(Optional.of(new ForkKey(requestDigest, "fork")));
        when(store.state("fork")).thenReturn(Optional.of(new State("fork", 8, null, "source", 2L, "THROUGH")));
        var receipt = service.fork("source", new ForkRequest(2, Boundary.THROUGH, 0), key, 2L, "ip");
        assertEquals("fork", receipt.sessionId()); assertEquals(0, receipt.revision());
        assertThrows(BusinessException.class, () -> service.fork("source",
                new ForkRequest(1, Boundary.BEFORE, 0), key, 2L, "ip"));
        verify(sessions, never()).saveAndFlush(any());
        verifyNoInteractions(audit);
    }

    private AiChatMessage message(long id, String role) {
        var message = new AiChatMessage(); message.setId(id); message.setSessionId("source");
        message.setRole(role); message.setContent("Historical content"); return message;
    }
}
