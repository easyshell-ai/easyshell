package com.easyshell.server.ai.chat;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class DelegationPromptConsistencyTest {
    @Test void catalogMatchesEveryPackagedInstructionAndItsExactRuntimeDigest() throws Exception {
        var resources = new PathMatchingResourcePatternResolver().getResources("classpath*:ai/prompts/*/*.txt");
        var catalog = BuiltinPrompt.catalog();
        assertThat(catalog).hasSize(resources.length)
                .extracting(d -> d.module() + "/" + d.id()).doesNotHaveDuplicates();
        for (var definition : catalog) {
            assertThat(definition.version()).isPositive();
            assertThat(definition.sha256()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(definition.content().getBytes(StandardCharsets.UTF_8))));
        }
    }

    @Test void opsPromptReferencesActualToolsAndOnlyFormalSlots() {
        assertThat(BuiltinPrompt.BASE.content())
                .contains("delegateTask", "childSessionId", "runId", "<background-result kind=\"subagent\">",
                        "expert / operations / security", "Children may delegate further")
                .doesNotContain("delegate_task", "get_task_result", "getTaskResult", "deepAnalysis", "scriptSafetyReview",
                        "explore Agent", "execute Agent", "analyze Agent", "子Agent无法再委派");
    }
}
