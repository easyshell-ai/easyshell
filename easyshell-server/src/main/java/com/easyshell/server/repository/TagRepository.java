package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Tag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TagRepository extends JpaRepository<Tag, Long> {

    interface TagWithAgentCount {
        Long getId();
        String getName();
        String getColor();
        long getAgentCount();
    }

    @Query("""
            select t.id as id, t.name as name, t.color as color, count(link.agentId) as agentCount
            from Tag t left join AgentTag link on link.tagId = t.id
            where t.id in :tagIds
            group by t.id, t.name, t.color
            """)
    List<TagWithAgentCount> findWithAgentCountsByIdIn(@Param("tagIds") Collection<Long> tagIds);

    Optional<Tag> findByName(String name);

    boolean existsByName(String name);

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Tag t where t.id = :id")
    Optional<Tag> lockById(@Param("id") Long id);
}
