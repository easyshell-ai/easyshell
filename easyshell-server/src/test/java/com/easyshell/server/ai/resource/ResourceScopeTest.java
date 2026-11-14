package com.easyshell.server.ai.resource;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class ResourceScopeTest {
    @Test void legacyConstructorIsHostOnlyAndClusterRequiresExplicitPositiveRevision() {
        assertThat(new ResourceScope("ra", ResourceType.HOST, "h", 1, 1L, "ip", List.of())
                .membershipRevision()).isZero();
        assertThatThrownBy(() -> new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 1L, "ip", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 1L, "ip", List.of(), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceScope("ra", ResourceType.HOST, "h", 1, 1L, "ip", List.of(), 1))
                .isInstanceOf(IllegalArgumentException.class);
        var old = new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 1L, "ip", List.of(), 1);
        var current = new ResourceScope("ra", ResourceType.CLUSTER, "7", 0, 1L, "ip", List.of(), 2);
        assertThat(current).isNotEqualTo(old);
    }
}
