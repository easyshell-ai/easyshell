package com.easyshell.server.ai.service;

import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.orchestrator.OrchestratorEngine;
import com.easyshell.server.ai.repository.AiChatSessionRepository;
import com.easyshell.server.ai.service.stream.ChatRunRecord;
import com.easyshell.server.ai.service.stream.ChatRunStore;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiDelegatedResultReadTest {
    private final AiChatSessionRepository sessions = mock(AiChatSessionRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiChatRuns runs = mock(AiChatRuns.class);
    private final AiDelegatedSessionWriter writer = mock(AiDelegatedSessionWriter.class);
    private final OrchestratorEngine engine = mock(OrchestratorEngine.class);
    private final ChatModelFactory models = mock(ChatModelFactory.class);
    private final AiToolContext parent = new AiToolContext(7L, "ip", "parent", new AiToolContext.Global());

    private AiDelegatedSessionService service(AiChatRuns registry) {
        var service = new AiDelegatedSessionService(writer, registry, engine, models);
        service.setResultAccess(sessions, users);
        return service;
    }

    private void lineage(String parentId) {
        var source = new AiChatSession();
        source.setId("parent");
        source.setUserId(99L); // Lite access is not a creator ACL.
        var child = new AiChatSession();
        child.setId("child");
        child.setParentSessionId(parentId);
        when(sessions.findById("parent")).thenReturn(Optional.of(source));
        when(sessions.findById("child")).thenReturn(Optional.of(child));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"other-parent", "grandchild-parent"})
    void refusesRootsSiblingsAndIndirectDescendants(String actualParent) {
        lineage(actualParent);
        when(runs.sessionId("run")).thenReturn("child");
        assertThatThrownBy(() -> service(runs).result(parent, "run"))
                .hasMessage("Direct child run required");
        verify(runs, never()).snapshot(anyString());
        verifyNoInteractions(writer, engine, models);
    }

    @Test void readsPersistentTerminalAfterRegistryRestartWithoutExecutionOrResourceRevalidation() {
        lineage("parent");
        var snapshot = new AiChatRuns.Snapshot("run", "child", "COMPLETED", 0, 0,
                "persisted answer", false, List.of(), "PERSISTED", 42L);
        var store = mock(ChatRunStore.class);
        when(store.find("run")).thenReturn(Optional.of(new ChatRunRecord(snapshot, true)));
        var recovered = service(new AiChatRuns(store)).result(parent, "run");
        assertThat(recovered).isEqualTo(new AiDelegatedSessionService.Result(
                "child", "run", "COMPLETED", "persisted answer"));
        verify(users).requireActive(7L);
        verifyNoInteractions(writer, engine, models);
    }

    @Test void inactiveUserCannotReadAnyRun() {
        doThrow(new IllegalStateException("inactive")).when(users).requireActive(7L);
        assertThatThrownBy(() -> service(runs).result(parent, "run")).hasMessage("inactive");
        verifyNoInteractions(sessions, runs, writer, engine, models);
    }

    @Test void mismatchedSnapshotCannotExposeAnotherSession() {
        lineage("parent");
        when(runs.sessionId("run")).thenReturn("child");
        when(runs.snapshot("run")).thenReturn(new AiChatRuns.Snapshot("run", "other", "COMPLETED",
                0, 0, "private", false, List.of(), "PERSISTED"));
        assertThatThrownBy(() -> service(runs).result(parent, "run"))
                .hasMessage("Delegated run session changed");
    }
}
