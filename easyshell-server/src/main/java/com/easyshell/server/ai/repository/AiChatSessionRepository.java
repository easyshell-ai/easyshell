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
import java.util.Collection;

@Repository
public interface AiChatSessionRepository extends JpaRepository<AiChatSession, String> {

    /** Caller must keep its transaction open through all sequence and business writes. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AiChatSession s where s.id = :id")
    Optional<AiChatSession> findByIdForUpdate(@Param("id") String id);

    @Query("select s.id from AiChatSession s where s.id in :ids")
    List<String> existingIds(@Param("ids") Collection<String> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from AiChatSession s where s.parentSessionId in :parents order by s.id")
    List<AiChatSession> lockChildren(@Param("parents") Collection<String> parents);

    /** The caller holds the corresponding session locks through deletion. */
    @Query(value = """
            SELECT s.id FROM ai_chat_session s WHERE s.id IN (:ids) AND (
                EXISTS (SELECT 1 FROM ai_chat_run_snapshot r WHERE r.session_id=s.id AND r.finished=FALSE)
                OR EXISTS (SELECT 1 FROM ai_chat_continuation c WHERE c.session_id=s.id
                    AND c.state IN ('WAITING','READY','RESUMING'))
                OR EXISTS (SELECT 1 FROM ai_chat_subagent_notification n
                    LEFT JOIN ai_chat_queued_message q ON q.id=n.queue_item_id
                    WHERE n.child_session_id=s.id AND (n.state='PENDING'
                        OR (n.state='DELIVERED' AND q.state IN ('PENDING','SENDING'))))
            ) LIMIT 1
            """, nativeQuery = true)
    Optional<String> findUnsettledChild(@Param("ids") Collection<String> ids);

    List<AiChatSession> findByUserIdOrderByUpdatedAtDesc(Long userId);
    List<AiChatSession> findByWorkspaceClusterIdOrderByUpdatedAtDesc(Long workspaceClusterId);
    List<AiChatSession> findByResourceAgentIdOrderByUpdatedAtDesc(String resourceAgentId);

    @Query("select s.id from AiChatSession s where s.userId = :owner and s.archivedAt is null "
            + "and s.parentSessionId in :parents and s.id not in :seen order by s.id")
    List<String> findActiveChildIds(@Param("owner") Long owner, @Param("parents") Collection<String> parents,
                                    @Param("seen") Collection<String> seen, Pageable limit);

    /** Keyset page of unwritten summaries; skips completed rows without offset drift while marking them. */
    @Query("select s from AiChatSession s where (s.summaryGenerated is null or s.summaryGenerated = false) "
            + "and s.id > :after order by s.id")
    List<AiChatSession> findSummarizationCandidatesAfter(@Param("after") String after, Pageable pageable);

    @Query("select s.id from AiChatSession s where s.userId = :owner and s.archivedAt is null "
            + "and s.parentSessionId is null and s.resourceAgentId is null and s.messageCount >= :minimum "
            + "and (s.summaryGenerated is null or s.summaryGenerated = false) "
            + "and not exists (select m.id from AiSessionSummary m where m.sessionId = s.id) "
            + "and s.id > :after order by s.id")
    List<String> findExperienceCandidatesAfter(@Param("owner") Long owner, @Param("minimum") int minimum,
                                               @Param("after") String after, Pageable page);
}
