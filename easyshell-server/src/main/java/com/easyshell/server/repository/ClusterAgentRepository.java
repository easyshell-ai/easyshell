package com.easyshell.server.repository;

import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.entity.ClusterAgentId;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
// Membership mutations belong to ClusterMembershipService, including revision advancement.
public interface ClusterAgentRepository extends org.springframework.data.repository.Repository<ClusterAgent, ClusterAgentId> {

    List<ClusterAgent> findByClusterId(Long clusterId);

    List<ClusterAgent> findByAgentId(String agentId);

    long countByClusterId(Long clusterId);

}
