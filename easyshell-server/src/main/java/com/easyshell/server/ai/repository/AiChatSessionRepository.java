package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiChatSession;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface AiChatSessionRepository extends JpaRepository<AiChatSession, String> {

    /** Caller must keep its transaction open through all sequence and business writes. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AiChatSession s where s.id = :id")
    Optional<AiChatSession> findByIdForUpdate(@Param("id") String id);

    List<AiChatSession> findByUserIdOrderByUpdatedAtDesc(Long userId);
    List<AiChatSession> findByWorkspaceClusterIdOrderByUpdatedAtDesc(Long workspaceClusterId);
    List<AiChatSession> findByResourceAgentIdOrderByUpdatedAtDesc(String resourceAgentId);

    /** Keyset page of unwritten summaries; skips completed rows without offset drift while marking them. */
    @Query("select s from AiChatSession s where (s.summaryGenerated is null or s.summaryGenerated = false) "
            + "and s.id > :after order by s.id")
    List<AiChatSession> findSummarizationCandidatesAfter(@Param("after") String after, Pageable pageable);
}
