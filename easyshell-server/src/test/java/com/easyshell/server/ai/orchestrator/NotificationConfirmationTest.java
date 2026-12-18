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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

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
        return run.call(() -> ServerToolInvocation.call(invocation, context, "sendNotification",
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
        assertThat(send("wecom", id)).contains("UNKNOWN").doesNotContain("hidden");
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
        send("telegram", run.newToolInvocationId());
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
        assertThat(send("telegram", run.newToolInvocationId())).isEqualTo("NOTIFICATION_DESTINATION_CHANGED");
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
        send("telegram", run.newToolInvocationId());
        assertThat(run.isCancelled()).isTrue();
        verifyNoInteractions(delivery);
    }
}
