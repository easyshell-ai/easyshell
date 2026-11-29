package com.easyshell.server.ai.orchestrator;

import com.easyshell.server.service.AuditLogService;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
        assertThat(pending.decision()).isCompletedWithValue(true);
        assertThat(manager.find(pending.id(), "session", 7L)).isNull();
        verify(audit).logSync(7L, "USER", "AI_PLATFORM_OPERATION_CONFIRM", "ai_platform_operation", pending.id(),
                "ADD_CLUSTER_MEMBERS", "127.0.0.1", "confirmed");
        assertThat(manager.decide(pending.id(), "session", 7L, false, "127.0.0.1")).isFalse();
    }
}
