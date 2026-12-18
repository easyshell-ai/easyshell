package com.easyshell.server.ai.service;

import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.resource.ResourceType;
import com.easyshell.server.ai.tool.scope.ResourceSelection;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ResourceSelectionTest {
    private final ResourceScope proof = new ResourceScope("resource", ResourceType.CLUSTER, "41", 0, 2L, "ip",
            List.of(new ResourceScope.HostTarget("a", 1), new ResourceScope.HostTarget("b", 2),
                    new ResourceScope.HostTarget("c", 3)), 7L);

    @Test void selectsTwoHostsWithTrustedGenerationsAndPreservesFullProof() {
        var selection = ResourceSelection.select(proof, List.of("b", "a"));
        assertThat(selection.parentProof()).isSameAs(proof);
        assertThat(selection.parentProof().hosts()).hasSize(3);
        assertThat(selection.selectedHosts()).containsExactly(proof.hosts().get(0), proof.hosts().get(1));
        selection.requireHost("a");
        assertThatThrownBy(() -> selection.requireHost("c")).hasMessageContaining("outside selected");
    }

    @Test void childCanOnlyRetainOrNarrowSelectedSet() {
        var selection = ResourceSelection.select(proof, List.of("a", "b"));
        assertThat(selection.narrow(null)).isSameAs(selection);
        assertThat(selection.narrow(List.of("b")).selectedHosts()).containsExactly(proof.hosts().get(1));
        assertThat(selection.narrow(List.of()).selectedHosts()).isEmpty();
        assertThatThrownBy(() -> selection.narrow(List.of("c"))).hasMessageContaining("cannot expand");
    }

    @Test void immutableSelectionRejectsForgedGenerationDuplicatesAndOutsideHosts() {
        var mutable = new ArrayList<>(List.of(proof.hosts().get(0)));
        var selection = new ResourceSelection(proof, mutable);
        mutable.clear();
        assertThat(selection.selectedHosts()).hasSize(1);
        assertThatThrownBy(() -> selection.selectedHosts().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new ResourceSelection(proof, List.of(new ResourceScope.HostTarget("a", 99))))
                .hasMessageContaining("outside parent proof");
        assertThatThrownBy(() -> new ResourceSelection(proof, List.of(proof.hosts().get(0), proof.hosts().get(0))))
                .hasMessageContaining("duplicated");
        assertThatThrownBy(() -> ResourceSelection.select(proof, List.of("a", "a"))).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> ResourceSelection.select(proof, List.of("other"))).hasMessageContaining("outside workspace");
    }

    @Test void emptyAndDefaultSelectionsHaveDifferentMeaningWithoutGlobalFallback() {
        assertThat(ResourceSelection.select(proof, null).selectedHosts()).hasSize(3);
        var empty = ResourceSelection.select(proof, List.of());
        assertThat(empty.selectedHosts()).isEmpty();
        assertThat(empty.parentProof()).isSameAs(proof);
        assertThatThrownBy(() -> empty.requireHost("a")).hasMessageContaining("outside selected");
    }

    @Test void evenUnselectedParentChangesInvalidateProof() {
        var selection = ResourceSelection.select(proof, List.of("a", "b"));
        selection.requireExactParent(proof);
        var changed = new ResourceScope("resource", ResourceType.CLUSTER, "41", 0, 2L, "ip",
                List.of(proof.hosts().get(0), proof.hosts().get(1), new ResourceScope.HostTarget("c", 4)), 8L);
        assertThatThrownBy(() -> selection.requireExactParent(changed)).hasMessageContaining("parent scope changed");
    }
}
