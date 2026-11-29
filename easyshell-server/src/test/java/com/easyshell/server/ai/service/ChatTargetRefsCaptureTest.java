package com.easyshell.server.ai.service;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.tool.scope.AiToolContext;
import com.easyshell.server.ai.tool.scope.HostSelection;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class ChatTargetRefsCaptureTest {
    @Test void absentCaptureAndExplicitEmptyHaveDifferentHistoryMeaning() {
        assertThat(AiChatService.capturedTargetRefs(null)).isNull();
        assertThat(AiChatService.capturedTargetRefs(
                new AiToolContext(1L, "ip", "s", new AiToolContext.Global()))).isNull();
        var empty = new AiToolContext(1L, "ip", "s", new AiToolContext.Hosts(new HostSelection(List.of())));
        assertThat(AiChatService.capturedTargetRefs(empty)).isEmpty();
    }

    @Test void subsetUsesSelectedIdentitiesAndFullProofOnlyForClusterProvenance() {
        var first = new ResourceScope.HostTarget("h1", 3);
        var second = new ResourceScope.HostTarget("h2", 4);
        var proof = new ResourceScope("resource", ResourceType.CLUSTER, "7", 0, 1L, "ip",
                List.of(first, second), 12);
        var context = new AiToolContext(1L, "ip", "s",
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of("h2"))));
        var refs = AiChatService.capturedTargetRefs(context);
        assertThat(refs).hasSize(1);
        var ref = refs.get(0);
        assertThat(ref.type()).isEqualTo("HOST");
        assertThat(ref.id()).isEqualTo("h2");
        assertThat(ref.generation()).isEqualTo(4L);
        assertThat(ref.sourceClusterId()).isEqualTo("7");
        assertThat(ref.membershipRevision()).isEqualTo(12L);
        assertThat(ref.name()).isNull();
        assertThat(ref.sourceClusterName()).isNull();
        var empty = new AiToolContext(1L, "ip", "s",
                new AiToolContext.Selected(ResourceSelection.select(proof, List.of())));
        assertThat(AiChatService.capturedTargetRefs(empty)).isEmpty();
    }

    @Test void hostProofDoesNotInventClusterOrNames() {
        var proof = new ResourceScope("resource", ResourceType.HOST, "h", 2, 1L, "ip",
                List.of(new ResourceScope.HostTarget("h", 2)));
        var context = new AiToolContext(1L, "ip", "s", new AiToolContext.Resource(proof));
        var ref = AiChatService.capturedTargetRefs(context).get(0);
        assertThat(ref.id()).isEqualTo("h");
        assertThat(ref.generation()).isEqualTo(2L);
        assertThat(ref.name()).isNull();
        assertThat(ref.sourceClusterId()).isNull();
        assertThat(ref.membershipRevision()).isNull();
    }
}
