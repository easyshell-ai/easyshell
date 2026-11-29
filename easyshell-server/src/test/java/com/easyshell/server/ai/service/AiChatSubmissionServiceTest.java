package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.dto.AiChatRequest;
import com.easyshell.server.ai.repository.AiChatSubmissionRepository;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    private final AiChatRuns.Snapshot run = new AiChatRuns.Snapshot("run-1", "new-session", "RUNNING",
            1, 0, "", false, List.of(), "PERSISTENT");

    @BeforeEach void setup() {
        source = new DriverManagerDataSource();
        source.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1_2_28__chat_submission_idempotency.sql"))
                .execute(source);
        jdbc = new JdbcTemplate(source);
        chat = mock(AiChatService.class);
        users = mock(LiteUserAccess.class);
        service = recreate();
        when(chat.startRun(any(), anyLong(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isPositive();
            return run;
        });
        when(chat.runSnapshot(eq(run.runId()), anyLong())).thenReturn(run);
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
        assertThat(recovered.run()).isEqualTo(run);
        assertThat(service.submit(request(), 1L, KEY, "another-ip").runId()).isEqualTo("run-1");
        verify(chat, times(1)).startRun(any(), eq(1L), anyString());
        assertThat(jdbc.queryForObject("SELECT key_digest FROM ai_chat_submission", String.class))
                .hasSize(64).doesNotContain(KEY);
        assertThat(jdbc.queryForObject("SELECT request_digest FROM ai_chat_submission", String.class)).hasSize(64);
    }

    @Test void changedIntentIsRejectedWithoutLeakingKeyOrStartingAgain() {
        service.submit(request(), 1L, KEY, "ip");
        var changed = request();
        changed.setWorkspaceClusterId(12L);
        assertThatThrownBy(() -> service.submit(changed, 1L, KEY, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409))
                .hasMessageNotContaining(KEY);
        verify(chat, times(1)).startRun(any(), anyLong(), anyString());
    }

    @Test void deterministicAdmissionRejectionIsSurfacedAndReleasesClaim() {
        doThrow(new com.easyshell.server.ai.security.ChatAdmissionRejection(409, "Child session is read-only"))
                .when(chat).startRun(any(), anyLong(), anyString());
        assertThatThrownBy(() -> service.submit(request(), 1L, KEY, "ip"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("Child session is read-only");
                });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        assertThatThrownBy(() -> service.lookup(1L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        verify(chat, times(1)).startRun(any(), anyLong(), anyString());
    }

    @Test void uncertainStartupRemainsUnknownAcrossRecreationAndNeverRedispatches() {
        doThrow(new IllegalStateException(KEY)).when(chat).startRun(any(), anyLong(), anyString());
        assertThat(service.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        service = recreate();
        assertThat(service.lookup(1L, KEY).retryable()).isFalse();
        assertThat(service.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        verify(chat, times(1)).startRun(any(), anyLong(), anyString());
        verify(chat, never()).runSnapshot(anyString(), anyLong());
    }

    @Test void associationFailureDoesNotReleaseClaim() {
        var repository = spy(new AiChatSubmissionRepository(jdbc, new DataSourceTransactionManager(source)));
        doThrow(new IllegalStateException("uncertain commit")).when(repository)
                .associate(anyLong(), anyString(), anyString(), anyString(), anyString());
        var uncertain = new AiChatSubmissionService(repository, chat, users, new ObjectMapper());
        assertThat(uncertain.submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        assertThat(recreate().submit(request(), 1L, KEY, "ip").status()).isEqualTo("UNKNOWN");
        verify(chat, times(1)).startRun(any(), anyLong(), anyString());
    }

    @Test void concurrentSubmissionSeesUnknownWhileOnlyClaimWinnerStarts() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return run;
        }).when(chat).startRun(any(), anyLong(), anyString());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> service.submit(request(), 1L, KEY, "ip"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = pool.submit(() -> recreate().submit(request(), 1L, KEY, "ip"));
            assertThat(second.get(5, TimeUnit.SECONDS).status()).isEqualTo("UNKNOWN");
            assertThat(service.lookup(1L, KEY).status()).isEqualTo("UNKNOWN");
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).runId()).isEqualTo("run-1");
            assertThat(recreate().lookup(1L, KEY).runId()).isEqualTo("run-1");
            verify(chat, times(1)).startRun(any(), anyLong(), anyString());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void sameKeyIsScopedToRealUserAndInactiveUserCannotLookupOrSubmit() {
        service.submit(request(), 1L, KEY, "ip");
        assertThatThrownBy(() -> service.lookup(2L, KEY))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
        assertThat(service.submit(request(), 2L, KEY, "ip").status()).isEqualTo("ASSOCIATED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isEqualTo(2);
        doThrow(new BusinessException(401, "Active user account required")).when(users).requireActive(2L);
        assertThatThrownBy(() -> service.lookup(2L, KEY)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.submit(request(), 2L, KEY, "ip")).isInstanceOf(BusinessException.class);
        verify(chat, times(2)).startRun(any(), anyLong(), anyString());
    }

    @Test void missingOrInvalidHeaderIsRejectedBeforeClaimWithoutEchoingValue() {
        for (String key : new String[] {null, "", "short", "secret invalid header value", "x".repeat(129)}) {
            assertThatThrownBy(() -> service.submit(request(), 1L, key, "ip"))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
            assertThatThrownBy(() -> service.lookup(1L, key)).isInstanceOf(BusinessException.class);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_submission", Integer.class)).isZero();
        verifyNoInteractions(chat);
    }
}
