package com.easyshell.server.repository;

import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.AgentTagId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface AgentTagRepository extends JpaRepository<AgentTag, AgentTagId> {

    List<AgentTag> findByAgentId(String agentId);

    List<AgentTag> findByAgentIdInOrderByAgentIdAscTagIdAsc(Collection<String> agentIds);

    interface Label {
        String getAgentId();
        String getName();
    }

    @Query("""
            select m.agentId as agentId, t.name as name from AgentTag m left join Tag t on t.id=m.tagId
            where m.agentId in :ids order by m.agentId, m.tagId
            """)
    List<Label> labels(@Param("ids") Collection<String> ids);

    List<AgentTag> findByTagId(Long tagId);

    @Query("""
            select new com.easyshell.server.repository.TargetMember(m.tagId, m.agentId)
            from AgentTag m where m.tagId in :ids
            order by m.tagId, m.agentId
            """)
    List<TargetMember> findTargetMembers(@Param("ids") List<Long> ids);

    @Query("""
            select new com.easyshell.server.repository.TargetMember(m.tagId, m.agentId)
            from AgentTag m join Agent a on a.id = m.agentId
            where m.tagId in :ids and a.status = 1
            order by m.tagId, m.agentId
            """)
    List<TargetMember> findOnlineTargetMembers(@Param("ids") List<Long> ids);

    void deleteByAgentIdAndTagId(String agentId, Long tagId);

    boolean existsByAgentIdAndTagId(String agentId, Long tagId);

    long countByTagId(Long tagId);

    @Query("select at.tagId, count(at) from AgentTag at group by at.tagId")
    List<Object[]> countAllByTag();
}
