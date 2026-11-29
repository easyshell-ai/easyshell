package com.easyshell.server.service;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DispatchEvidenceRoutingTest {
    @Test void legacyHumanVerifierOnlyAcceptsWorkflowReferences() {
        DispatchEvidenceVerifier legacy = new DispatchEvidenceVerifier() {
            public DispatchAuthority supports() { return DispatchAuthority.HUMAN_APPROVED; }
            public String verify(String ref, String script, Long user) { return null; }
        };
        assertThat(legacy.acceptsEvidence("workflow_approval:run:1")).isTrue();
        assertThat(legacy.acceptsEvidence("dispatch_confirmation:00000000-0000-0000-0000-000000000000")).isFalse();
        assertThat(legacy.acceptsEvidence("task_legacy")).isFalse();
        assertThat(legacy.acceptsEvidence(null)).isFalse();
    }
}
