package com.easyshell.server.ai.team.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TeamFeaturePolicyTest {
    @Test void defaultOffStillAllowsHistoricalQualification() {
        var policy = new TeamFeaturePolicy(false);
        var q = policy.qualification(null, false, true);
        assertTrue(q.historyReadable());
        assertFalse(q.messageStoreAvailable());
        assertFalse(q.conversationAvailable());
        assertFalse(q.executionAvailable());
        assertEquals("TEAM_DISABLED", assertThrows(TeamFailure.class, () -> policy.requireCreate(null)).getMessage());
    }

    @Test void openingStorageDoesNotOpenBoundModelOrExecutionCapabilities() {
        var policy = new TeamFeaturePolicy(true);
        assertTrue(policy.qualification(null, false, true).messageStoreAvailable());
        assertFalse(policy.qualification(null, false, true).conversationAvailable());
        assertFalse(policy.qualification(null, false, true).executionAvailable());
        assertFalse(policy.qualification("resource", false, true).messageStoreAvailable());
        assertFalse(policy.qualification(null, true, true).messageStoreAvailable());
        assertFalse(policy.qualification(null, false, false).messageStoreAvailable());
        assertEquals("MESSAGE_STORE_UNAVAILABLE", assertThrows(TeamFailure.class,
                () -> policy.requireCreate("resource")).getMessage());
    }
}
