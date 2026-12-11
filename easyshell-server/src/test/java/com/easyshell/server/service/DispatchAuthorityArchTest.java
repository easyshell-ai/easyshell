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
            "DispatchAuthority.java",               // 枚举自身
            "DispatchEvidenceVerifier.java",        // 证据校验接口
            "DispatchConfirmationService.java",     // 持久化本人最终意图确认
            "TaskService.java",                     // 门禁重载签名
            "TaskServiceImpl.java",                 // 门禁实现（BANNED 硬规则 + HUMAN_APPROVED 证据）
            "HostIntelligenceService.java",         // BUILTIN_READONLY_SCRIPT（内置探测脚本）
            "HostFactsService.java",                // BUILTIN_READONLY_SCRIPT（主机分类事实探测）
            "HostInventoryService.java",            // BUILTIN_READONLY_SCRIPT（固定脚本的主机清单采集）
            "BuiltinDetectionScriptVerifier.java",  // BUILTIN_READONLY_SCRIPT 证据
            "ScheduledTaskEvidenceVerifier.java",   // USER_SCHEDULED_TASK：未完成意图绑定，恒拒绝
            // A workflow approval ancestor authorizes script-exec dispatch (§6.3.2).
            "ScriptExecNodeExecutor.java",          // HUMAN_APPROVED（工作流审批祖先授权）
            "WorkflowApprovalEvidenceVerifier.java", // HUMAN_APPROVED 证据（workflow_approval 行）
            "MonitorProbeService.java",              // MONITOR_PROBE：用户启用的 Shell 监控
            "MonitorProbeEvidenceVerifier.java"      // MONITOR_PROBE 证据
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
