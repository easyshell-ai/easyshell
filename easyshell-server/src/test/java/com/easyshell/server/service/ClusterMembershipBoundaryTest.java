package com.easyshell.server.service;

import com.easyshell.server.repository.ClusterAgentRepository;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import static org.assertj.core.api.Assertions.*;

class ClusterMembershipBoundaryTest {
    @Test void membershipRepositoryExposesNoMutationOrInheritedJpaWrites() {
        assertThat(Arrays.stream(ClusterAgentRepository.class.getMethods()).map(java.lang.reflect.Method::getName))
                .containsOnly("findByClusterId", "findByAgentId", "countByClusterId",
                        "findTargetMembers", "findOnlineTargetMembers");
    }
}
