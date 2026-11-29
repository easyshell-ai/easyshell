package com.easyshell.server.ai.context;

import org.junit.jupiter.api.Test;

import static com.easyshell.server.ai.context.ChatExecutionMode.*;
import static com.easyshell.server.ai.context.ChatExecutionMode.ToolEffect.*;
import static org.junit.jupiter.api.Assertions.*;

class ChatExecutionModeTest {
    @Test
    void delegationCannotWidenAnAncestorPlanCeiling() {
        assertEquals(PLAN, PLAN.inherit(BUILD));
        assertEquals(PLAN, BUILD.inherit(PLAN).inherit(BUILD));
        assertEquals(BUILD, BUILD.inherit(BUILD));
        assertThrows(NullPointerException.class, () -> PLAN.inherit(null));
    }

    @Test
    void planRejectsEverySideEffectEvenWhenAnAgentAllowsIt() {
        assertTrue(PLAN.permits(READ));
        assertTrue(PLAN.permits(DELEGATE));
        assertFalse(PLAN.permits(MUTATE));
        assertFalse(PLAN.permits(DISPATCH));
        assertFalse(PLAN.permits(CONSUME_CONFIRMATION));
    }

    @Test
    void unknownRegistrationNeverGrantsCapabilities() {
        for (var mode : ChatExecutionMode.values()) {
            assertFalse(mode.permits(null));
            assertFalse(mode.permits(UNCLASSIFIED));
        }
        assertTrue(BUILD.permits(DISPATCH));
        assertTrue(BUILD.permits(MUTATE));
        assertTrue(BUILD.permits(CONSUME_CONFIRMATION));
    }
}
