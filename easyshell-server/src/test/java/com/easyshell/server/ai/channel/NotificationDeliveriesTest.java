package com.easyshell.server.ai.channel;

import com.easyshell.server.ai.channel.ChannelMessageRouter.PushReceipt;
import com.easyshell.server.ai.channel.NotificationDeliveries.Request;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NotificationDeliveriesTest {
    private static final String KEY = "notice-request-123";
    private final ChannelMessageRouter router = mock(ChannelMessageRouter.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private JdbcTemplate jdbc;
    private NotificationDeliveries notices;

    @BeforeEach
    void setUp() {
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        jdbc = new JdbcTemplate(db);
        notices = new NotificationDeliveries(jdbc, router, new SensitiveDataFilter(), users, new ObjectMapper(),
                new DataSourceTransactionManager(db));
    }

    @Test
    void reviewedMessagesCannotChangeDestinationOrReplayAnUncertainSubmission() {
        when(router.destinationRevision("telegram")).thenReturn("changed", "reviewed");
        assertThatThrownBy(() -> notices.submitReviewed(1, KEY, "body", "telegram", "reviewed"))
                .isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_notification_delivery", Integer.class)).isZero();
        when(router.pushMessageDetailed("telegram", "body", "reviewed")).thenThrow(new IllegalStateException());
        var result = notices.submitReviewed(1, KEY, "body", "telegram", "reviewed");
        assertThat(result.channels().get(0).outcome()).isEqualTo(PushOutcome.UNKNOWN);
        assertThat(notices.submitReviewed(1, KEY, "body", "telegram", "reviewed")).isEqualTo(result);
        verify(router).pushMessageDetailed("telegram", "body", "reviewed");
        assertThatThrownBy(() -> notices.lookup(1, KEY)).isInstanceOf(BusinessException.class);
    }

    @Test
    void duplicateDuringSendingReadsTheClaimAndCannotRepeatAnUncertainPush() throws Exception {
        var request = new Request("Maintenance token=private-value", List.of("wecom", "telegram", "wechat-work"));
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        when(router.pushMessageDetailed(eq("telegram"), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(call.getArgument(1, String.class)).doesNotContain("private-value");
            started.complete(null);
            release.get(10, TimeUnit.SECONDS);
            return new PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED,
                    "target-2", PushOutcome.PUSH_FAILED));
        });
        when(router.pushMessageDetailed(eq("wechat-work"), anyString())).thenThrow(new IllegalStateException());
        var first = CompletableFuture.supplyAsync(() -> notices.submit(1, KEY, request));
        try {
            started.get(10, TimeUnit.SECONDS);
            assertThat(notices.submit(1, KEY, request).channels()).extracting(NotificationDeliveries.Channel::outcome)
                    .containsExactly(PushOutcome.UNKNOWN, PushOutcome.UNKNOWN);
            assertThatThrownBy(() -> notices.lookup(2, KEY)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getCode()).isEqualTo(404));
            assertThatThrownBy(() -> notices.submit(1, KEY, new Request("other", request.channels())))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        } finally {
            release.complete(null);
        }
        var receipt = first.get(10, TimeUnit.SECONDS);
        assertThat(receipt.channels()).extracting(NotificationDeliveries.Channel::channel).containsExactly("telegram", "wechat-work");
        assertThat(receipt.channels().get(0).partial()).isTrue();
        assertThat(receipt.channels().get(0).targets()).containsEntry("target-2", PushOutcome.PUSH_FAILED);
        assertThat(receipt.channels().get(1).outcome()).isEqualTo(PushOutcome.UNKNOWN);
        assertThat(notices.lookup(1, KEY)).isEqualTo(receipt);
        assertThat(notices.submit(1, KEY, new Request(request.message(), List.of("telegram", "wechat-work")))).isEqualTo(receipt);
        verify(router, times(2)).pushMessageDetailed(anyString(), anyString());
        assertThat(jdbc.queryForList("SELECT receipt_json FROM ai_notification_channel", String.class).toString())
                .doesNotContain("Maintenance", "private-value");
    }

    @Test
    void revocationStopsRemainingChannelsAndReplayDoesNotResumeTheBatch() {
        var request = new Request("Maintenance", List.of("slack", "telegram"));
        when(router.pushMessageDetailed(eq("slack"), anyString())).thenAnswer(call -> {
            doThrow(BusinessException.coded(403, "ACCOUNT_DISABLED")).when(users).requireActive(1L);
            return new PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.DELIVERED));
        });
        assertThatThrownBy(() -> notices.submit(1, KEY, request)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("NOTIFICATION_DELIVERY_UNCERTAIN"));
        reset(users);
        assertThat(notices.submit(1, KEY, request).channels()).extracting(NotificationDeliveries.Channel::outcome)
                .containsExactly(PushOutcome.DELIVERED, PushOutcome.UNKNOWN);
        verify(router, never()).pushMessageDetailed(eq("telegram"), anyString());
    }

    @Test
    void contradictoryReceiptsCannotConfirmDeliveryOrCauseAnotherAttempt() {
        var request = new Request("Maintenance", List.of("slack", "telegram"));
        when(router.pushMessageDetailed(anyString(), anyString())).thenReturn(
                new PushReceipt(PushOutcome.DELIVERED, Map.of()),
                new PushReceipt(PushOutcome.DELIVERED, Map.of("target-1", PushOutcome.PUSH_FAILED)));
        assertThat(notices.submit(1, KEY, request).channels()).extracting(NotificationDeliveries.Channel::outcome)
                .containsExactly(PushOutcome.UNKNOWN, PushOutcome.UNKNOWN);
        notices.submit(1, KEY, request);
        verify(router, times(2)).pushMessageDetailed(anyString(), anyString());
    }

    @Test
    void explicitChannelsAreRequiredBeforeAdmission() {
        for (var scope : List.of(List.<String>of(), List.of("telegram", "unlisted"), List.of(" "))) {
            assertThatThrownBy(() -> notices.submit(1, KEY, new Request("body", scope)))
                    .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_notification_delivery", Integer.class)).isZero();
        verifyNoInteractions(router);
    }
}
