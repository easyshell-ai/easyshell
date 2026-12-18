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

    @Query(value = """
            SELECT a.id FROM agent a JOIN host_identity i ON i.agent_id=a.id
            WHERE a.id IN (:ids) AND i.active=1 AND i.generation>0
              AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(a.id)
              AND CAST(i.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
            """, nativeQuery = true)
    List<String> findActiveAgentIds(@Param("ids") List<String> ids);

    @Query("select a.id from Agent a where "
            + "a.status = 2 or (a.status = 1 and (a.lastHeartbeatEpochMs < :epochThreshold "
            + "or (a.lastHeartbeatEpochMs is null and (a.lastHeartbeat is null or a.lastHeartbeat < :legacyThreshold))))")
    List<String> findStatusCandidates(@Param("epochThreshold") long epochThreshold,
                                      @Param("legacyThreshold") LocalDateTime legacyThreshold);

    @Query(value = "SELECT COUNT(*), "
            + "COALESCE(SUM(CASE WHEN a.status = 1 THEN 1 ELSE 0 END), 0), "
            + "COALESCE(SUM(CASE WHEN a.status = 2 THEN 1 ELSE 0 END), 0), "
            + "AVG(CASE WHEN a.status = 1 THEN a.cpu_usage END), "
            + "AVG(CASE WHEN a.status = 1 THEN a.mem_usage END), "
            + "AVG(CASE WHEN a.status = 1 THEN a.disk_usage END), "
            + "COALESCE(SUM(CASE WHEN a.status = 1 AND a.cpu_usage > 80 THEN 1 ELSE 0 END), 0), "
            + "COALESCE(SUM(CASE WHEN a.status = 1 AND a.mem_usage > 80 THEN 1 ELSE 0 END), 0), "
            + "COALESCE(SUM(CASE WHEN a.status = 1 AND a.disk_usage > 90 THEN 1 ELSE 0 END), 0) "
            + "FROM agent a JOIN host_identity i ON i.agent_id = a.id "
            + "WHERE i.active = 1 AND i.generation > 0", nativeQuery = true)
    Object[] dashboardAggregate();

    List<Agent> findByStatusAndLastHeartbeatBefore(Integer status, LocalDateTime threshold);

    long countByStatus(Integer status);

    List<Agent> findByStatusOrderByLastHeartbeatDesc(Integer status);

    @Query("select a.id from Agent a where lower(a.id) like :q "
            + "or lower(a.hostname) like :q or lower(a.ip) like :q "
            + "or lower(a.reportedIp) like :q or lower(a.connectionIp) like :q")
    List<String> findIdsMatching(@Param("q") String query);
}
