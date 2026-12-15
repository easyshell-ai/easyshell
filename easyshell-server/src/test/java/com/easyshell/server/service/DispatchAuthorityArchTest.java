package com.easyshell.server.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Architectural guard for DispatchAuthority (C-6, dispatch scope design §6.3.2).
 *
 * <p>The authority enum is server-internal and cannot be bound from a request body.
 * Its callers must match the allowlist of dispatch entry points, reviewed callers
 * and evidence verifiers. Adding a caller must update this test for review.
 * TaskCreateRequest must not regain an exemption field such as riskCleared.</p>
 */
class DispatchAuthorityArchTest {

    private static final Set<String> ALLOWED_REFERENCES = Set.of(
            "DispatchAuthority.java",               // The enum itself
            "DispatchEvidenceVerifier.java",        // Evidence verification interface
            "DispatchConfirmationService.java",     // Persists the user's final confirmation
            "TaskService.java",                     // Dispatch overloads
            "TaskServiceImpl.java",                 // Enforces BANNED and checks HUMAN_APPROVED evidence
            "HostIntelligenceService.java",         // BUILTIN_READONLY_SCRIPT for detection
            "HostFactsService.java",                // BUILTIN_READONLY_SCRIPT for classification facts
            "HostInventoryService.java",            // BUILTIN_READONLY_SCRIPT for host inventory
            "BuiltinDetectionScriptVerifier.java",  // BUILTIN_READONLY_SCRIPT evidence
            "ScheduledTaskEvidenceVerifier.java",   // Rejects USER_SCHEDULED_TASK until intent binding is supported
            "ScheduledDispatchWaves.java",          // Carries the original gate decision through transactional staging
            "ScheduledSendGuard.java",              // Verifies low-risk or signed HUMAN_APPROVED evidence on send
            // A workflow approval ancestor authorizes script-exec dispatch (§6.3.2).
            "ScriptExecNodeExecutor.java",          // HUMAN_APPROVED via a workflow approval ancestor
            "WorkflowApprovalEvidenceVerifier.java", // HUMAN_APPROVED evidence from workflow_approval
            "MonitorProbeService.java",              // MONITOR_PROBE for user-enabled shell monitoring
            "MonitorProbeEvidenceVerifier.java",     // MONITOR_PROBE evidence
            "AiOpsRepairService.java",              // Exact reuse in a new event, scoped to the same host generation
            "AiOpsRepairReuseVerifier.java"         // AI_OPS_REUSE evidence consumption
    );

    @Test
    @DisplayName("引用 DispatchAuthority 的类集合必须精确等于白名单")
    void onlyWhitelistedClassesMayReferenceDispatchAuthority() throws IOException {
        Set<String> referencing = new TreeSet<>();
        try (var walk = Files.walk(Path.of("src/main/java"))) {
            for (Path path : walk.filter(Files::isRegularFile).toList()) {
                String content = Files.readString(path);
                if (content.contains("DispatchAuthority")) {
                    referencing.add(path.getFileName().toString());
                }
            }
        }
        assertThat(referencing).containsExactlyInAnyOrderElementsOf(ALLOWED_REFERENCES);
    }

    @Test
    @DisplayName("TaskCreateRequest 永不再出现 riskCleared 豁免字段（1.1.2 旁路不回退）")
    void taskCreateRequest_hasNoExemptionField() throws IOException {
        Path dto = Path.of("src/main/java/com/easyshell/server/model/dto/TaskCreateRequest.java");
        assertThat(Files.readString(dto)).doesNotContain("riskCleared");
    }
}
