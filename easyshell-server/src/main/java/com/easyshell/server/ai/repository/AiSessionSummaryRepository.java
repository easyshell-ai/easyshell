package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiSessionSummary;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface AiSessionSummaryRepository extends JpaRepository<AiSessionSummary, Long> {

    Optional<AiSessionSummary> findBySessionId(String sessionId);

    boolean existsBySessionId(String sessionId);

    boolean existsByUserId(Long userId);

    List<AiSessionSummary> findByUserIdAndEmbeddingIdIn(Long userId, Collection<String> embeddingIds);

    List<AiSessionSummary> findByUserIdOrderByCreatedAtDesc(Long userId);

    Page<AiSessionSummary> findByUserId(Long userId, Pageable pageable);

    Optional<AiSessionSummary> findByIdAndUserId(Long id, Long userId);

    Optional<AiSessionSummary> findBySessionIdAndUserId(String sessionId, Long userId);

    List<AiSessionSummary> findTop8ByUserIdAndPinnedAtIsNotNullOrderByPinnedAtDescIdDesc(Long userId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query(value = """
            UPDATE ai_session_summary
            SET pinned_at = CASE WHEN :pinned = TRUE THEN COALESCE(pinned_at,CURRENT_TIMESTAMP(6)) ELSE NULL END
            WHERE id=:id AND user_id=:userId
            """, nativeQuery = true)
    int updatePin(@Param("userId") Long userId, @Param("id") Long id, @Param("pinned") boolean pinned);

    List<AiSessionSummary> findByUserId(Long userId);

    List<AiSessionSummary> findByUserIdAndIdGreaterThanOrderByIdAsc(Long userId, Long id, Pageable pageable);

    @Modifying
    @Transactional
    @Query("update AiSessionSummary s set s.embeddingId = :embeddingId "
            + "where s.id = :id and s.userId = :userId and (s.embeddingId is null or trim(s.embeddingId) = '')")
    int assignMissingEmbeddingId(@Param("userId") Long userId, @Param("id") Long id, @Param("embeddingId") String embeddingId);
}
