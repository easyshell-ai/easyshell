package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.channel.ChannelMessageRouter;
import com.easyshell.server.ai.channel.NotificationDeliveries;
import com.easyshell.server.ai.channel.PushOutcome;
import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.NotificationTool;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.support.TemplateH2Database;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class NotificationConfirmationTest {
    private final AiToolContext context = new AiToolContext(17L, "ip", "session", new AiToolContext.Global());
    private final OrchestrationRun run = new OrchestrationRun("run");
    private final PlatformOperationConfirmationManager decisions = new PlatformOperationConfirmationManager();
    private final NotificationDeliveries delivery = mock(NotificationDeliveries.class);
    private final ChannelMessageRouter router = mock(ChannelMessageRouter.class);
    private final NotificationTool tool = new NotificationTool(router, delivery, mock(LiteUserAccess.class),
            new SensitiveDataFilter(), new PlatformOperationGate(decisions), new ObjectMapper()).forContext(context);

    private String send(String channel, String invocation) {
        var captured = capture(channel, invocation);
        assertThat(captured.failure()).isNull();
        return captured.value();
    }

    private ServerToolInvocation.Captured<String> capture(String channel, String invocation) {
        return run.call(() -> ServerToolInvocation.capture(invocation, context, "sendNotification",
                () -> tool.sendNotification("text password=hidden", channel, "warning")));
    }

    @Test void onlyAnExactFreshDecisionCanSubmitTheDisplayedBody() {
        run.bindInteractiveToolContext(context);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        when(router.destinationRevision("wechat-work")).thenReturn("revision");
        String id = run.newToolInvocationId();
        String message = "WARNING: text password=***";
        when(router.canDeliverExactly("wechat-work", message)).thenReturn(true);
        when(delivery.submitReviewed(17L, id, message, "wechat-work", "revision")).thenReturn(
                new NotificationDeliveries.Receipt(List.of(new NotificationDeliveries.Channel(
                        "wechat-work", PushOutcome.UNKNOWN, false, Map.of()))));
        run.bindSession("session", event -> {
            var card = event.getPlatformOperationData();
            assertThat(card).containsEntry("action", "SEND_NOTIFICATION").containsEntry("notificationMessage", message)
                    .containsEntry("target", "wechat-work").containsEntry("risk", "EXTERNAL_DELIVERY");
            assertThat(Instant.parse((String) card.get("expiresAt"))).isAfter(Instant.now());
            String operation = (String) card.get("operationId");
            assertThat(decisions.decide(operation, "session", 18L, true, "ip")).isFalse();
            assertThat(decisions.decide(operation, "other", 17L, true, "ip")).isFalse();
            verifyNoInteractions(delivery);
            assertThat(decisions.decide(operation, "session", 17L, true, "ip")).isTrue();
            assertThat(decisions.decide(operation, "session", 17L, true, "ip")).isFalse();
        });
        var captured = capture("wecom", id);
        assertThat(captured.admitted()).isTrue();
        assertThat(captured.outcome()).isEqualTo(new ToolOutcome(id, "sendNotification",
                ToolOutcome.Status.UNKNOWN, "NOTIFICATION_DELIVERY_UNCERTAIN"));
        assertThat(captured.value()).contains("UNKNOWN").doesNotContain("hidden");
        verify(delivery).submitReviewed(17L, id, message, "wechat-work", "revision");
        verifyNoMoreInteractions(delivery);
    }

    @Test void bindingDoesNotAuthorizeBroadcastOrAnUnconfirmedSend() {
        run.bindSession("session", event -> {
            String operation = (String) event.getPlatformOperationData().get("operationId");
            assertThat(decisions.decide(operation, "session", 17L, false, "ip")).isTrue();
        });
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        assertThat(send("telegram", run.newToolInvocationId())).isEqualTo("NOTIFICATION_DENIED");
        run.bindInteractiveToolContext(context);
        assertThat(send("", run.newToolInvocationId())).isEqualTo("NOTIFICATION_INVALID_CHANNEL");
        when(router.destinationRevision("telegram")).thenReturn("revision");
        assertThat(send("telegram", run.newToolInvocationId())).isEqualTo("NOTIFICATION_INVALID_MESSAGE");
        when(router.canDeliverExactly(eq("telegram"), anyString())).thenReturn(true);
        var declined = capture("telegram", run.newToolInvocationId());
        assertThat(declined.admitted()).isFalse();
        assertThat(declined.outcome().status()).isEqualTo(ToolOutcome.Status.REJECTED);
        run.bindExecutionMode(ChatExecutionMode.PLAN);
        assertThat(send("telegram", run.newToolInvocationId())).isEqualTo("NOTIFICATION_DENIED");
        verify(router).destinationRevision("telegram");
        verifyNoInteractions(delivery);
    }

    @Test void staleDestinationsRemainARejectionAndAreNotReportedAsAnAttempt() {
        run.bindInteractiveToolContext(context);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> assertThat(decisions.decide(
                (String) event.getPlatformOperationData().get("operationId"), "session", 17L, true, "ip")).isTrue());
        when(router.canDeliverExactly(eq("telegram"), anyString())).thenReturn(true);
        when(router.destinationRevision("telegram")).thenReturn("prior");
        when(delivery.submitReviewed(eq(17L), anyString(), anyString(), eq("telegram"), eq("prior")))
                .thenThrow(BusinessException.coded(409, "NOTIFICATION_DESTINATION_CHANGED"));
        var changed = capture("telegram", run.newToolInvocationId());
        assertThat(changed.value()).isEqualTo("NOTIFICATION_DESTINATION_CHANGED");
        assertThat(changed.outcome().status()).isEqualTo(ToolOutcome.Status.REJECTED);
    }

    @Test void cancellationAfterTheDecisionClosesAdmissionBeforeDelivery() {
        run.bindInteractiveToolContext(context);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        when(router.canDeliverExactly(eq("telegram"), anyString())).thenReturn(true);
        when(router.destinationRevision("telegram")).thenReturn("revision");
        run.bindSession("session", event -> {
            String operation = (String) event.getPlatformOperationData().get("operationId");
            assertThat(decisions.decide(operation, "session", 17L, true, "ip")).isTrue();
            run.cancel();
        });
        var cancelled = capture("telegram", run.newToolInvocationId());
        assertThat(cancelled.admitted()).isFalse();
        assertThat(cancelled.outcome().status()).isEqualTo(ToolOutcome.Status.CANCELLED);
        assertThat(run.isCancelled()).isTrue();
        verifyNoInteractions(delivery);
    }

    @ParameterizedTest
    @CsvSource({"complete, SUCCEEDED", "declined, FAILED", "unavailable, REJECTED", "partial, UNKNOWN",
            "partialUnknown, UNKNOWN", "invalid, UNKNOWN", "missing, UNKNOWN", "other, UNKNOWN",
            "extra, UNKNOWN", "lostAck, UNKNOWN", "damaged, UNKNOWN", "gap, UNKNOWN"})
    void onlyTheReviewedConsistentReceiptCanEstablishTheOutcomeAndDeliveryIsNeverRetried(
            String scenario, ToolOutcome.Status expected) {
        String id = run.newToolInvocationId();
        run.bindInteractiveToolContext(context);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> assertThat(decisions.decide(
                (String) event.getPlatformOperationData().get("operationId"), "session", 17L, true, "ip")).isTrue());
        when(router.canDeliverExactly(eq("telegram"), anyString())).thenReturn(true);
        when(router.destinationRevision("telegram")).thenReturn("revision");
        String body = "WARNING: text password=***";
        when(delivery.submitReviewed(17L, id, body, "telegram", "revision")).thenAnswer(call -> {
            if (scenario.equals("lostAck")) throw new IllegalStateException("NOTIFICATION_DELIVERED");
            if (scenario.equals("damaged")) throw BusinessException.coded(500, "NOTIFICATION_RECEIPT_UNAVAILABLE");
            if (scenario.equals("missing")) return null;
            var outcome = switch (scenario) {
                case "declined" -> PushOutcome.PUSH_FAILED;
                case "unavailable" -> PushOutcome.INVALID_TARGET;
                default -> PushOutcome.DELIVERED;
            };
            var targets = switch (scenario) {
                case "invalid", "unavailable" -> Map.<String, PushOutcome>of();
                case "gap" -> Map.of("target-2", outcome);
                case "partial", "partialUnknown" -> Map.of("target-1", PushOutcome.DELIVERED, "target-2",
                        scenario.equals("partial") ? PushOutcome.PUSH_FAILED : PushOutcome.UNKNOWN);
                default -> Map.of("target-1", outcome);
            };
            var channel = new NotificationDeliveries.Channel(scenario.equals("other") ? "discord" : "telegram",
                    outcome, targets.size() == 2, targets);
            return new NotificationDeliveries.Receipt(scenario.equals("extra") ? List.of(channel, channel) : List.of(channel));
        });
        var result = capture("telegram", id);
        assertThat(result.failure()).isNull();
        assertThat(result.admitted()).isTrue();
        assertThat(result.outcome().matches(id, "sendNotification")).isTrue();
        assertThat(result.outcome().status()).isEqualTo(expected);
        verify(delivery).submitReviewed(17L, id, body, "telegram", "revision");
        verifyNoMoreInteractions(delivery);
    }

    @Test void anUncertainReviewedDeliveryKeepsItsClaimAcrossFreshBindings() {
        var db = new DriverManagerDataSource(TemplateH2Database.newUrl(";MODE=MySQL;DATABASE_TO_LOWER=TRUE"), "sa", "");
        var jdbc = new JdbcTemplate(db);
        var users = mock(LiteUserAccess.class);
        String id = run.newToolInvocationId();
        run.bindInteractiveToolContext(context);
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> assertThat(decisions.decide(
                (String) event.getPlatformOperationData().get("operationId"), "session", 17L, true, "ip")).isTrue());
        when(router.canDeliverExactly("telegram", "INFO: demo")).thenReturn(true);
        when(router.destinationRevision("telegram")).thenReturn("revision");
        when(router.pushMessageDetailed("telegram", "INFO: demo", "revision"))
                .thenThrow(new IllegalStateException("DELIVERED"));
        for (int i = 0; i < 2; i++) {
            var ledger = new NotificationDeliveries(jdbc, router, new SensitiveDataFilter(), users,
                    new ObjectMapper(), new DataSourceTransactionManager(db));
            var binding = new NotificationTool(router, ledger, users, new SensitiveDataFilter(),
                    new PlatformOperationGate(decisions), new ObjectMapper()).forContext(context);
            var result = run.call(() -> ServerToolInvocation.capture(id, context, "sendNotification",
                    () -> binding.sendNotification("demo", "telegram", "info")));
            assertThat(result.failure()).isNull();
            assertThat(result.outcome().status()).isEqualTo(ToolOutcome.Status.UNKNOWN);
        }
        verify(router).pushMessageDetailed("telegram", "INFO: demo", "revision");
        assertThat(jdbc.queryForObject("SELECT state FROM ai_notification_channel", String.class)).isEqualTo("UNKNOWN");
    }
}
