package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.ClusterRequest;
import com.easyshell.server.model.entity.Cluster;
import com.easyshell.server.repository.AgentRepository;
import com.easyshell.server.repository.ClusterAgentRepository;
import com.easyshell.server.repository.ClusterRepository;
import com.easyshell.server.service.classification.RuleModels.BatchStatus;
import com.easyshell.server.service.classification.RuleRepository;
import com.easyshell.server.service.impl.ClusterServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClusterMutationLockTest {
    private final ClusterRepository clusters = mock(ClusterRepository.class);
    private final ClusterAgentRepository members = mock(ClusterAgentRepository.class);
    private final AgentRepository agents = mock(AgentRepository.class);
    private final ClusterMembershipService memberships = mock(ClusterMembershipService.class);
    private final ClusterServiceImpl service = new ClusterServiceImpl(clusters, members, agents, memberships);

    @Test void memberMutationsDelegateOnlyToCentralService() {
        service.addAgents(7L, List.of("host"));
        service.removeAgent(7L, "host");
        verify(memberships).addAgents(7L, List.of("host"));
        verify(memberships).removeAgent(7L, "host");
        verifyNoInteractions(clusters, members, agents);
    }

    @Test void deleteLocksParentAndRemovesMembersBeforeDeletingParent() {
        var rules = mock(RuleRepository.class);
        var customFields = mock(ClusterCustomFieldService.class);
        new ClusterServiceImpl(clusters, members, agents, memberships, customFields, rules).delete(7L);
        var order = inOrder(memberships, rules, customFields, clusters);
        order.verify(memberships).requireParent(7L);
        order.verify(rules).finishOpenBatches(eq(7L), eq(BatchStatus.CANCELLED), eq("CLUSTER_DELETED"), any());
        order.verify(customFields).deleteCluster(7L);
        order.verify(memberships).deleteMembers(7L);
        order.verify(clusters).deleteById(7L);
        verifyNoInteractions(members, agents);
    }

    @Test void metadataUpdateLocksParentBeforeLoadingAndSaving() {
        var cluster = new Cluster(); cluster.setId(7L); cluster.setName("old");
        when(clusters.findById(7L)).thenReturn(Optional.of(cluster));
        when(clusters.save(cluster)).thenReturn(cluster);
        var request = new ClusterRequest(); request.setName("new");
        service.update(7L, request);
        var order = inOrder(memberships, clusters);
        order.verify(memberships).requireParent(7L);
        order.verify(clusters).findById(7L);
        order.verify(clusters).save(cluster);
        assertThat(cluster.getMembershipRevision()).isOne();
    }

    @Test void missingParentPreventsMetadataAndDeleteWrites() {
        when(memberships.requireParent(7L)).thenThrow(new BusinessException(404, "Cluster not found"));
        assertThatThrownBy(() -> service.update(7L, new ClusterRequest())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(clusters, members, agents);
    }
}
