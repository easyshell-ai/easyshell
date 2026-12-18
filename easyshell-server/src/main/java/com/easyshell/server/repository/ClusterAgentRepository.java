package com.easyshell.server.repository;

import com.easyshell.server.model.entity.ClusterAgent;
import com.easyshell.server.model.entity.ClusterAgentId;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
// Membership mutations belong to ClusterMembershipService, including revision advancement.
public interface ClusterAgentRepository extends org.springframework.data.repository.Repository<ClusterAgent, ClusterAgentId> {

    List<ClusterAgent> findByClusterId(Long clusterId);

    @Query("""
            select new com.easyshell.server.repository.TargetMember(m.clusterId, m.agentId)
            from ClusterAgent m where m.clusterId in :ids
            order by m.clusterId, m.agentId
            """)
    List<TargetMember> findTargetMembers(@Param("ids") List<Long> ids);

    @Query("""
            select new com.easyshell.server.repository.TargetMember(m.clusterId, m.agentId)
            from ClusterAgent m join Agent a on a.id = m.agentId
            where m.clusterId in :ids and a.status = 1
            order by m.clusterId, m.agentId
            """)
    List<TargetMember> findOnlineTargetMembers(@Param("ids") List<Long> ids);

    List<ClusterAgent> findByAgentId(String agentId);

    long countByClusterId(Long clusterId);

}
