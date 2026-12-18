package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.model.FindingScriptRef;
import com.easyshell.server.hostsecurity.model.HostSecurityScriptKind;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.easyshell.server.support.TemplateH2Database;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatSubmissionServiceTest {
    private static final String KEY = "submission-key-0001";
    private DriverManagerDataSource source;
    private JdbcTemplate jdbc;
    private AiChatService chat;
    private LiteUserAccess users;
    private AiChatSubmissionService service;
    private AtomicInteger executed;
    private final AiChatRuns.Snapshot run = new AiChatRuns.Snapshot("run-1", "new-session", "RUNNING",
            1, 0, "", false, List.of(), "PERSISTENT");

    @BeforeEach void setup() {
        source = new DriverManagerDataSource();
        source.setUrl(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"));
        source.setUsername("sa");
        source.setPassword("");
        jdbc = new JdbcTemplate(source);
        chat = mock(AiChatService.class);
        users = mock(LiteUserAccess.class);
        service = recreate();
        executed = new AtomicInteger();
        when(chat.startRun(any(), anyLong(), anyString(), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            call.<BiConsumer<String, String>>getArgument(3).accept(run.runId(), run.sessionId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission WHERE state='ASSOCIATED' AND user_id=?",
                    Integer.class, call.<Long>getArgument(1))).isEqualTo(1);
            executed.incrementAndGet();
            return run;
        });
        when(chat.submittedRunSnapshot(eq(run.runId()), eq(run.sessionId()), anyLong())).thenReturn(run);
    }

    private AiChatSubmissionService recreate() {
        return new AiChatSubmissionService(new AiChatSubmissionRepository(new JdbcTemplate(source),
                new DataSourceTransactionManager(source)), chat, users, new ObjectMapper());
    }

    private AiChatRequest request() {
        var request = new AiChatRequest();
        request.setMessage("hello");
        request.setAttachmentIds(List.of("attachment-1"));
        return request;
    }

    @Test void lostNewSessionResponseCanBeLookedUpAfterServiceRecreationAndDuplicateReturnsSameRun() {
        assertThat(service.submit(request(), 1L, KEY, "ip").runId()).isEqualTo("run-1");
        service = recreate();
        var recovered = service.lookup(1L, KEY);
        assertThat(recovered.status()).isEqualTo("ASSOCIATED");
        assertThat(recovered.sessionId()).isEqualTo("new-session");
        assertThat(recovered.reviewFork()).isNull();
        assertThat(recovered.run()).isEqualTo(run);
        assertThat(service.submit(request(), 1L, KEY, "another-ip").runId()).isEqualTo("run-1");
        verify(chat, times(1)).startRun(any(), eq(1L), anyString(), any());
        assertThat(jdbc.queryForObject("SELECT key_digest FROM ai_chat_submission", String.class))
                .hasSize(64).doesNotContain(KEY);
        // Frozen digest of this request before the optional autoApprove field was introduced.
        assertThat(jdbc.queryForObject("SELECT request_digest FROM ai_chat_submission", String.class))
                .isEqualTo("7a28bcec64ac38db87e13e2e3548b9602b7b71beaf7cdc80b7d75f8d54702c36");
        var altered = request();
        altered.setAutoApprove(new AiAutoApproveService.PolicyRequest("BACKEND", List.of("MEDIUM"), null));
        assertThatThrownBy(() -> service.submit(altered, 1L, KEY, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
    }

    @Test void generationReceiptsAreActorScopedAndIndependentOfChatKeysAndBindTheWholeReference() {
        var ref = new FindingScriptRef(1, "2:host", 3, HostSecurityScriptKind.VERIFY, 7);
        var launch = new ChatLaunch.Generation(ref);
        when(chat.startGenerationRun(eq(launch), anyString(), any())).thenAnswer(call -> {
            call.<BiConsumer<String, String>>getArgument(2).accept(run.runId(), run.sessionId());
            throw new IllegalStateException("Lost admission acknowledgement");
        });
        assertThat(service.abandon(7L, KEY).status()).isEqualTo("ABANDONED");
        assertThatThrownBy(() -> service.lookupGeneration(7L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(service.submitGeneration(ref, KEY, "ip").run()).isEqualTo(run);
        var restarted = recreate();
        assertThat(restarted.lookupGeneration(7L, KEY).run()).isEqualTo(run);
        assertThat(restarted.submitGeneration(ref, KEY, "other-ip").run()).isEqualTo(run);
        assertThat(restarted.lookup(7L, KEY).status()).isEqualTo("ABANDONED");
        assertThatThrownBy(() -> restarted.lookupGeneration(8L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        for (var changed : List.of(new FindingScriptRef(12, ":host", 3, ref.kind(), 7),
                new FindingScriptRef(1, "2:HOST", 3, ref.kind(), 7),
                new FindingScriptRef(1, ref.agentId(), 4, ref.kind(), 7),
                new FindingScriptRef(1, ref.agentId(), 3, HostSecurityScriptKind.REMEDIATE, 7))) {
            assertThatThrownBy(() -> restarted.submitGeneration(changed, KEY, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        }
        verify(chat).startGenerationRun(any(), anyString(), any());
        verify(chat, never()).initializeApproval(anyLong(), anyString(), any());
    }

    @Test void anUnexpectedNewTranscriptCannotBecomeAReviewThroughItsName() {
        var input = request();
        input.setInteractiveChat(true);
        input.setSessionId("ops_incident_original");
        assertThatThrownBy(() -> service.submit(input, 1L, KEY, "ip"))
                .isInstanceOf(com.easyshell.server.ai.security.ChatAdmissionRejection.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        assertThat(executed).hasValue(0);
    }

    @Test void failedPolicyInitializationRollsBackAssociationAndNeverRunsOrRetries() {
        var submitted = request();
        submitted.setInteractiveChat(true);
        submitted.setAutoApprove(new AiAutoApproveService.PolicyRequest("FRONTEND", List.of("MEDIUM"), null));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("ASSOCIATED");
            throw new IllegalStateException("Cannot persist opt-in");
        }).when(chat).initializeApproval(1L, run.sessionId(), submitted.getAutoApprove());
        assertThat(service.submit(submitted, 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_chat_submission", String.class)).isEqualTo("UNKNOWN");
        assertThat(recreate().submit(submitted, 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        verify(chat, times(1)).initializeApproval(1L, run.sessionId(), submitted.getAutoApprove());
        assertThat(executed).hasValue(0);
    }

    @Test void changedIntentIsRejectedWithoutLeakingKeyOrStartingAgain() {
        service.submit(request(), 1L, KEY, "ip");
        var changed = request();
        changed.setWorkspaceClusterId(12L);
        assertThatThrownBy(() -> service.submit(changed, 1L, KEY, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessageNotContaining(KEY);
        verify(chat, times(1)).startRun(any(), anyLong(), anyString(), any());
    }

    @Test void questionDecisionIsFrozenAndBoundToTheExactSubmissionDigest() {
        var input = request();
        input.setSessionId("new-session");
        input.setCancelQuestion(new AiChatRequest.CancelQuestion("first", 7));
        assertThat(service.submit(input, 1L, KEY, "ip").runId()).isEqualTo("run-1");
        assertThat(recreate().submit(input, 1L, KEY, "ip").runId()).isEqualTo("run-1");
        input.setCancelQuestion(new AiChatRequest.CancelQuestion("first", 8));
        assertThatThrownBy(() -> service.submit(input, 1L, KEY, "ip")).hasMessage("Idempotency request conflict");
        input.setCancelQuestion(null);
        assertThatThrownBy(() -> service.submit(input, 1L, KEY, "ip")).hasMessage("Idempotency request conflict");
        verify(chat).startRun(argThat(frozen -> new AiChatRequest.CancelQuestion("first", 7)
                .equals(frozen.getCancelQuestion())), eq(1L), anyString(), any());
    }

    @Test void deterministicAdmissionRejectionIsSurfacedAndReleasesClaim() {
        doThrow(new com.easyshell.server.ai.security.ChatAdmissionRejection(409, "Child session is read-only"))
                .when(chat).startRun(any(), anyLong(), anyString(), any());
        assertThatThrownBy(() -> service.submit(request(), 1L, KEY, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("Child session is read-only");
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        assertThatThrownBy(() -> service.lookup(1L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        verify(chat, times(1)).startRun(any(), anyLong(), anyString(), any());
    }

    @Test void uncertainStartupRemainsUnknownAcrossRecreationAndNeverRedispatches() {
        doThrow(new IllegalStateException(KEY)).when(chat).startRun(any(), anyLong(), anyString(), any());
        assertThat(service.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        service = recreate();
        assertThat(service.lookup(1L, KEY).retryable()).isFalse();
        assertThat(service.abandon(1L, KEY).status()).isEqualTo("UNKNOWN");
        assertThat(service.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        verify(chat, times(1)).startRun(any(), anyLong(), anyString(), any());
        verify(chat, never()).submittedRunSnapshot(anyString(), anyString(), anyLong());
    }

    @Test void unusedKeyIsPermanentlyFencedAndUserScoped() {
        assertThat(service.abandon(1L, KEY).status()).isEqualTo("ABANDONED");
        service = recreate();
        assertThat(service.lookup(1L, KEY).status()).isEqualTo("ABANDONED");
        assertThat(service.abandon(1L, KEY).status()).isEqualTo("ABANDONED");
        assertThat(service.submit(request(), 1L, KEY, "late-ip").status()).isEqualTo("ABANDONED");
        verifyNoInteractions(chat);
        assertThat(service.submit(request(), 2L, KEY, "another-ip").status()).isEqualTo("ASSOCIATED");
        assertThat(service.abandon(2L, KEY).run()).isEqualTo(run);
        verify(chat).startRun(any(), eq(2L), anyString(), any());
    }

    @Test void acceptedKeyStillResolvesWhenTheRunSnapshotIsGone() {
        service.submit(request(), 1L, KEY, "ip");
        when(chat.submittedRunSnapshot(run.runId(), run.sessionId(), 1L))
                .thenThrow(new BusinessException(410, "Run unavailable"));
        var recovered = recreate().abandon(1L, KEY);
        assertThat(recovered.status()).isEqualTo("ASSOCIATED");
        assertThat(recovered.sessionId()).isEqualTo(run.sessionId());
        assertThat(recovered.run().status()).isEqualTo("INTERRUPTED");
        verify(chat).startRun(any(), anyLong(), anyString(), any());
    }

    @Test void deletedSessionReturnsOnlyTheOriginalAcceptanceReceipt() {
        assertThat(service.submit(request(), 1L, KEY, "ip").run()).isEqualTo(run);
        when(chat.submittedRunSnapshot(run.runId(), run.sessionId(), 1L))
                .thenThrow(new BusinessException(404, "Session not found"));
        var recovered = recreate().lookup(1L, KEY);
        assertThat(recovered.status()).isEqualTo("ASSOCIATED");
        assertThat(recovered.runId()).isEqualTo(run.runId());
        assertThat(recovered.sessionId()).isEqualTo(run.sessionId());
        assertThat(recovered.sessionUnavailable()).isTrue();
        assertThat(recovered.run()).isNull();
        assertThat(recovered.retryable()).isFalse();
        assertThat(recreate().abandon(1L, KEY)).isEqualTo(recovered);
        assertThat(recreate().submit(request(), 1L, KEY, "ip")).isEqualTo(recovered);
        assertThatThrownBy(() -> recreate().lookup(2L, KEY)).isInstanceOf(BusinessException.class);
        verify(chat).startRun(any(), anyLong(), anyString(), any());
    }

    @Test void associationFailureDoesNotReleaseClaim() {
        var repository = spy(new AiChatSubmissionRepository(jdbc, new DataSourceTransactionManager(source)));
        doThrow(new IllegalStateException("uncertain commit")).when(repository)
                .associate(anyLong(), anyString(), anyString(), anyString(), anyString());
        var uncertain = new AiChatSubmissionService(repository, chat, users, new ObjectMapper());
        assertThat(uncertain.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        assertThat(recreate().submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        verify(chat, times(1)).startRun(any(), anyLong(), anyString(), any());
        assertThat(executed).hasValue(0);
    }

    @Test void concurrentSubmissionSeesUnknownWhileOnlyClaimWinnerStarts() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            call.<BiConsumer<String, String>>getArgument(3).accept(run.runId(), run.sessionId());
            return run;
        }).when(chat).startRun(any(), anyLong(), anyString(), any());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> service.submit(request(), 1L, KEY, "ip"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> recreate().submit(request(), 1L, KEY, "ip"));
            assertThat(second.get(5, TimeUnit.SECONDS).status()).isEqualTo("UNKNOWN");
            assertThat(service.lookup(1L, KEY).status()).isEqualTo("UNKNOWN");
            assertThat(service.abandon(1L, KEY).status()).isEqualTo("UNKNOWN");
            assertThat(service.retire(1L, KEY).canRetire()).isFalse();
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).runId()).isEqualTo("run-1");
            assertThat(recreate().lookup(1L, KEY).runId()).isEqualTo("run-1");
            verify(chat, times(1)).startRun(any(), anyLong(), anyString(), any());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void expiredWorkerCannotBindAndOperatorRetiresWithoutMakingTheKeyReusable() {
        doAnswer(call -> {
            ageClaim();
            call.<BiConsumer<String, String>>getArgument(3).accept(run.runId(), run.sessionId());
            executed.incrementAndGet();
            return run;
        }).when(chat).startRun(any(), anyLong(), anyString(), any());
        var expired = service.submit(request(), 1L, KEY, "ip");
        assertThat(expired.status()).isEqualTo("UNKNOWN");
        assertThat(expired.canRetire()).isTrue();
        assertThat(executed).hasValue(0);
        assertThat(recreate().abandon(1L, KEY).status()).isEqualTo("UNKNOWN");
        assertThatThrownBy(() -> service.retire(2L, KEY)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getCode()).isEqualTo(404));
        assertThat(recreate().retire(1L, KEY).status()).isEqualTo("RETIRED");
        assertThat(recreate().lookup(1L, KEY).status()).isEqualTo("RETIRED");
        assertThat(recreate().submit(request(), 1L, KEY, "ip").status()).isEqualTo("RETIRED");
        verify(chat).startRun(any(), anyLong(), anyString(), any());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isEqualTo(1);
    }

    @Test void expiredRejectionKeepsTheKeyAndCommittedAssociationSurvivesAStartupError() {
        doAnswer(call -> {
            ageClaim();
            throw new com.easyshell.server.ai.security.ChatAdmissionRejection(409, "Rejected");
        }).doAnswer(call -> {
            call.<BiConsumer<String, String>>getArgument(3).accept(run.runId(), run.sessionId());
            ageClaim();
            throw new IllegalStateException("Lost binding acknowledgement");
        }).when(chat).startRun(any(), anyLong(), anyString(), any());
        assertThat(service.submit(request(), 1L, KEY, "ip").canRetire()).isTrue();
        assertThat(service.submit(request(), 1L, KEY, "ip").canRetire()).isTrue();
        assertThat(service.submit(request(), 2L, KEY, "ip").status()).isEqualTo("ASSOCIATED");
        assertThat(recreate().retire(2L, KEY).run()).isEqualTo(run);
        verify(chat, times(2)).startRun(any(), anyLong(), anyString(), any());
    }

    private void ageClaim() {
        jdbc.update("UPDATE ai_chat_submission SET created_at=TIMESTAMPADD(SECOND,-121,CURRENT_TIMESTAMP(6))");
    }

    @Test void sameKeyIsScopedToRealUserAndInactiveUserCannotLookupOrSubmit() {
        service.submit(request(), 1L, KEY, "ip");
        assertThatThrownBy(() -> service.lookup(2L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(service.submit(request(), 2L, KEY, "ip").status()).isEqualTo("ASSOCIATED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isEqualTo(2);
        doThrow(new BusinessException(401, "Active user account required")).when(users).requireActive(2L);
        assertThatThrownBy(() -> service.lookup(2L, KEY)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.abandon(2L, KEY)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.submit(request(), 2L, KEY, "ip")).isInstanceOf(BusinessException.class);
        verify(chat, times(2)).startRun(any(), anyLong(), anyString(), any());
    }

    @Test void missingOrInvalidHeaderIsRejectedBeforeClaimWithoutEchoingValue() {
        for (String key : new String[] {null, "", "short", "secret invalid header value", "x".repeat(129)}) {
            assertThatThrownBy(() -> service.submit(request(), 1L, key, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
            assertThatThrownBy(() -> service.lookup(1L, key)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.abandon(1L, key)).isInstanceOf(BusinessException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        verifyNoInteractions(chat);
    }

    @Test void reservedQueueKeysCannotBePreclaimedReadOrRetiredEvenWithACallbackOrQueueFlag() {
        var key = "chat-queue-0000000000000000042";
        var input = request();
        input.setQueuedChat(true);
        for (boolean existing : List.of(false, true)) {
            if (existing) {
                jdbc.update("""
                        INSERT INTO ai_chat_submission(user_id,key_digest,request_digest,state)
                        VALUES(1,?,?,'UNKNOWN')
                        """, AiChatSubmissionService.queueKeyDigest(42), "d".repeat(64));
                ageClaim();
            }
            assertThatThrownBy(() -> service.submit(input, 1L, key, "ip")).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.submit(input, 1L, key, "ip", (run, id) -> {}))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.lookup(1L, key)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.abandon(1L, key)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.retire(1L, key)).isInstanceOf(BusinessException.class);
            assertThat(jdbc.queryForList("SELECT request_digest FROM ai_chat_submission", String.class))
                    .isEqualTo(existing ? List.of("d".repeat(64)) : List.of());
        }
        verifyNoInteractions(chat);
    }
}
