package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.PlatformOperationConfirmationManager.Decision;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.ServerToolInvocation;
import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PlatformOperationConfirmationManagerTest {
    @Test void exactActorAndSessionOnlyCanDecideOnceAndAuditBeforeRelease() {
        AuditLogService audit = mock(AuditLogService.class);
        var manager = new PlatformOperationConfirmationManager(audit);
        var pending = manager.register("session", 7L, Map.of("action", "ADD_CLUSTER_MEMBERS", "clusterId", 3L));
        assertThat(manager.find(pending.id(), "other", 7L)).isNull();
        assertThat(manager.decide(pending.id(), "session", 8L, true, "127.0.0.1")).isFalse();
        assertThat(manager.decide(pending.id(), "session", 7L, true, "127.0.0.1")).isTrue();
        assertThat(pending.decision()).isCompletedWithValue(Decision.APPROVED);
        assertThat(manager.find(pending.id(), "session", 7L)).isNull();
        verify(audit).logSync(7L, "USER", "AI_PLATFORM_OPERATION_CONFIRM", "ai_platform_operation", pending.id(),
                "ADD_CLUSTER_MEMBERS", "127.0.0.1", "confirmed");
        assertThat(manager.decide(pending.id(), "session", 7L, false, "127.0.0.1")).isFalse();
    }

    @Test void decisionObserversCannotApproveAndCancellationDuringAuditWins() {
        var audit = mock(AuditLogService.class);
        var manager = new PlatformOperationConfirmationManager(audit);
        var pending = manager.register("session", 7L, Map.of("action", "ADD_CLUSTER_MEMBERS"));
        pending.decision().complete(Decision.APPROVED);
        assertThat(pending.decision()).isNotDone();
        doAnswer(call -> {
            manager.cancel(pending.id());
            return null;
        }).when(audit).logSync(7L, "USER", "AI_PLATFORM_OPERATION_CONFIRM", "ai_platform_operation",
                pending.id(), "ADD_CLUSTER_MEMBERS", "ip", "confirmed");
        assertThat(manager.decide(pending.id(), "session", 7L, true, "ip")).isFalse();
        assertThat(pending.decision()).isCompletedWithValue(Decision.CANCELLED);
    }

    @ParameterizedTest
    @CsvSource({"decline, REJECTED", "expire, TIMED_OUT", "cancel, CANCELLED", "cancelApproved, CANCELLED",
            "changed, REJECTED", "session, REJECTED", "actor, REJECTED", "emitFailure, FAILED",
            "opaque, UNKNOWN", "lostAck, UNKNOWN"})
    void onlyAnExactLiveApprovalAdmitsTheSupplierAndNoResponseTextProvesSuccess(String scenario, Status expected) {
        var run = new OrchestrationRun("run");
        var manager = new PlatformOperationConfirmationManager();
        var gate = new PlatformOperationGate(manager);
        var context = new AiToolContext(7L, "ip", "session", new AiToolContext.Global());
        var writes = new AtomicInteger();
        run.bindExecutionMode(ChatExecutionMode.BUILD);
        run.bindSession("session", event -> {
            String id = (String) event.getPlatformOperationData().get("operationId");
            assertThat(scenario).isNotIn("actor", "expire");
            if (scenario.equals("emitFailure")) throw new IllegalStateException("SUCCEEDED");
            if (scenario.equals("cancel")) {
                run.cancel();
                return;
            }
            assertThat(manager.decide(id, "session", 7L, !scenario.equals("decline"), "ip")).isTrue();
            if (scenario.equals("cancelApproved")) run.cancel();
            if (scenario.equals("session")) run.bindSession("other", ignored -> {});
            if (scenario.equals("changed")) run.registerPlatformConfirmation(id, Map.of("action", "OTHER"));
        });
        var result = run.call(() -> ServerToolInvocation.capture("invocation", context, "requestCreateCluster",
                () -> gate.requestUntil(run, scenario.equals("actor") ? 8L : 7L, Map.of("action", "CREATE_CLUSTER"),
                        "demo", Map.of(), scenario.equals("expire") ? Instant.EPOCH : null, () -> {
                            writes.incrementAndGet();
                            if (scenario.equals("lostAck")) throw new IllegalStateException("REJECTED");
                            return "{\"status\":\"SUCCEEDED\",\"code\":\"CREATED\"}";
                        })));
        assertThat(result.admitted()).isEqualTo(expected == Status.UNKNOWN);
        assertThat(writes.get()).isEqualTo(result.admitted() ? 1 : 0);
        assertThat(result.failure() != null).isEqualTo(scenario.equals("lostAck"));
        assertThat(result.outcome().matches("invocation", "requestCreateCluster")).isTrue();
        assertThat(result.outcome().status()).isEqualTo(expected);
    }
}
