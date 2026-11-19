package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Agent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface AgentRepository extends JpaRepository<Agent, String> {

    List<Agent> findByStatus(Integer status);

    @Query("select a.id from Agent a where "
            + "(a.status in (1, 2) and (a.lastHeartbeat is null or a.lastHeartbeat < :unstableThreshold)) "
            + "or (a.status = 2 and a.lastHeartbeat >= :unstableThreshold)")
    List<String> findStatusCandidates(@Param("unstableThreshold") LocalDateTime unstableThreshold);

    List<Agent> findByStatusAndLastHeartbeatBefore(Integer status, LocalDateTime threshold);

    long countByStatus(Integer status);

    List<Agent> findByStatusOrderByLastHeartbeatDesc(Integer status);
}
