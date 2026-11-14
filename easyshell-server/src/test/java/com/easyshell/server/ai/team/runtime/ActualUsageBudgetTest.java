package com.easyshell.server.ai.team.runtime;

import com.easyshell.server.ai.team.model.*;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import static org.junit.jupiter.api.Assertions.*;

class ActualUsageBudgetTest {
    @Test void unknownInputHasNoInventedCountOrReservation() {
        var input = snapshot(TeamBudgetMode.ACTUAL_USAGE, InputCountStatus.UNKNOWN, null, null, null);
        assertNull(input.inputTokenCount()); assertNull(input.tokenCounter()); assertNull(input.maxInputTokens());
        assertEquals(0, input.reservedTokens());
    }
    @Test void strictKeepsTrustedPositiveReservationAndRejectsUnknownCount() {
        assertEquals(125, snapshot(TeamBudgetMode.STRICT, InputCountStatus.COUNTED, "trusted", 25L, 100L).reservedTokens());
        assertThrows(IllegalArgumentException.class, () -> snapshot(TeamBudgetMode.STRICT, InputCountStatus.UNKNOWN, null, null, null));
        assertThrows(IllegalArgumentException.class, () -> snapshot(TeamBudgetMode.STRICT, InputCountStatus.COUNTED, "trusted", 0L, 100L));
    }
    @Test void actualUsageCannotSmugglePlaceholderTokensOrCounter() {
        assertThrows(IllegalArgumentException.class, () -> snapshot(TeamBudgetMode.ACTUAL_USAGE, InputCountStatus.UNKNOWN, "fake", 1L, 100L));
        assertThrows(IllegalArgumentException.class, () -> snapshot(TeamBudgetMode.ACTUAL_USAGE, InputCountStatus.COUNTED, null, null, null));
    }
    private RuntimeInputStore.InputSnapshot snapshot(TeamBudgetMode mode, InputCountStatus status, String counter, Long count, Long max) {
        return new RuntimeInputStore.InputSnapshot("id", "s", "t", "w", 1L, 1L, "p", "i", "template", "v1",
                1, "{}", 1, "{}", "digest", "config", counter, count, max, 100L, 1000L,
                LocalDateTime.of(2026, 1, 1, 0, 0), mode, status);
    }
}
