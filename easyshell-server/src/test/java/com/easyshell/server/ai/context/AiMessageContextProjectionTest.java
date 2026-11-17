package com.easyshell.server.ai.context;

import org.junit.jupiter.api.Test;

import java.util.List;

import static com.easyshell.server.ai.context.AiMessageContextRequests.Boundary.*;
import static org.junit.jupiter.api.Assertions.*;

class AiMessageContextProjectionTest {
    private final AiMessageContextProjection.MessageRef user1 = ref(1, "user", false);
    private final AiMessageContextProjection.MessageRef assistant1 = ref(2, "assistant", true);
    private final AiMessageContextProjection.MessageRef user2 = ref(3, "user", false);
    private final AiMessageContextProjection.MessageRef assistant2 = ref(4, "assistant", true);

    @Test
    void revertAndContinueDoesNotReintroduceExcludedMessages() {
        var original = List.of(user1, assistant1, user2, assistant2);
        var reverted = AiMessageContextProjection.revert(original, 3);
        var newMessage = new AiMessageContextProjection.MessageRef("source", 5, "user", false);
        assertEquals(List.of(user1, assistant1, newMessage),
                AiMessageContextProjection.append(reverted.active(), newMessage));
        assertEquals(List.of(user2, assistant2), reverted.excluded());
        assertEquals(4, original.size());
        assertThrows(UnsupportedOperationException.class, () -> reverted.active().clear());
    }

    @Test
    void forkKeepsOriginalProvenanceWithoutCreatingFakeMessageIds() {
        var original = List.of(user1, assistant1, user2, assistant2);
        assertEquals(List.of(user1, assistant1), AiMessageContextProjection.fork(original, 3, BEFORE));
        var fork = AiMessageContextProjection.fork(original, 2, THROUGH);
        assertSame(user1, fork.get(0));
        assertEquals("source", fork.get(1).sourceSessionId());
        assertEquals(List.of(user1, assistant1), fork);
    }

    @Test
    void unsafeOrMissingBoundariesCannotProducePartialTurns() {
        var original = List.of(user1, assistant1, user2);
        assertThrows(IllegalArgumentException.class, () -> AiMessageContextProjection.revert(original, 2));
        assertThrows(IllegalArgumentException.class, () -> AiMessageContextProjection.revert(original, 99));
        assertThrows(IllegalArgumentException.class, () -> AiMessageContextProjection.fork(original, 2, BEFORE));
        assertThrows(IllegalArgumentException.class, () -> AiMessageContextProjection.fork(original, 3, THROUGH));
        var unfinished = List.of(user1, ref(9, "assistant", false));
        assertThrows(IllegalArgumentException.class, () -> AiMessageContextProjection.fork(unfinished, 9, THROUGH));
    }

    @Test
    void duplicatedProvenanceFailsClosed() {
        assertThrows(IllegalArgumentException.class,
                () -> AiMessageContextProjection.revert(List.of(user1, user1), 1));
        assertThrows(IllegalArgumentException.class,
                () -> AiMessageContextProjection.append(List.of(user1), user1));
    }

    private AiMessageContextProjection.MessageRef ref(long id, String role, boolean completed) {
        return new AiMessageContextProjection.MessageRef("source", id, role, completed);
    }
}
