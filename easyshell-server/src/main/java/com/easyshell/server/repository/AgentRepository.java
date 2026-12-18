package com.easyshell.server.repository;

import com.easyshell.server.model.entity.Agent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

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

    interface HeartbeatStatus {
        String getId();
        long getGeneration();
        int getStatus();
        Long getHeartbeatEpochMs();
        LocalDateTime getHeartbeatTime();
        String getGlobalInterval();
        LocalDateTime getGlobalChangedAt();
        String getOverrideJson();
        LocalDateTime getOverrideChangedAt();
        String getPreviousRuntime();
    }

    // A longer cadence needs the applied report from this generation's latest heartbeat.
    String HEARTBEAT_STATUS = """
            SELECT a.id AS id, i.generation AS generation, a.status AS status,
                   a.last_heartbeat_epoch_ms AS heartbeatEpochMs, a.last_heartbeat AS heartbeatTime,
                   CONCAT('',s.config_value) AS globalInterval, s.updated_at AS globalChangedAt,
                   CONCAT('',c.config_json) AS overrideJson, c.updated_at AS overrideChangedAt,
                   CASE WHEN a.runtime_generation=i.generation AND a.runtime_updated_at>=a.last_heartbeat
                        THEN CONCAT('',a.runtime_json) END AS previousRuntime
            FROM agent a JOIN host_identity i ON i.agent_id=a.id
            LEFT JOIN system_config s ON s.config_key='agent.heartbeat.interval'
            LEFT JOIN agent_config_override c ON c.agent_id=a.id
              AND OCTET_LENGTH(c.agent_id)=OCTET_LENGTH(a.id)
              AND CAST(c.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
            WHERE i.active=1 AND i.generation>0 AND a.status IN (1,2)
              AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(a.id)
              AND CAST(i.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
            """;

    @Query(value = HEARTBEAT_STATUS + """
              AND (a.last_heartbeat_epoch_ms<=:epochThreshold OR (a.last_heartbeat_epoch_ms IS NULL
                   AND (a.last_heartbeat IS NULL OR a.last_heartbeat<=:legacyThreshold)))
            """, nativeQuery = true)
    List<HeartbeatStatus> findStatusCandidates(@Param("epochThreshold") long epochThreshold,
                                              @Param("legacyThreshold") LocalDateTime legacyThreshold);

    @Query(value = HEARTBEAT_STATUS + " AND a.id=:id", nativeQuery = true)
    Optional<HeartbeatStatus> findHeartbeatStatus(@Param("id") String id);

    @Modifying
    @Query("update Agent a set a.status=:next, a.updatedAt=:now where a.id=:id and a.status=:currentStatus")
    int changeHeartbeatStatus(@Param("id") String id, @Param("currentStatus") int currentStatus,
                              @Param("next") int next, @Param("now") LocalDateTime now);

    List<Agent> findByStatusAndLastHeartbeatBefore(Integer status, LocalDateTime threshold);

    long countByStatus(Integer status);

    List<Agent> findByStatusOrderByLastHeartbeatDesc(Integer status);

    @Query("select a.id from Agent a where lower(a.id) like :q "
            + "or lower(a.hostname) like :q or lower(a.ip) like :q "
            + "or lower(a.reportedIp) like :q or lower(a.connectionIp) like :q")
    List<String> findIdsMatching(@Param("q") String query);
}
