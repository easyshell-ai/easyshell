package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiSessionSummary;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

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

    List<AiSessionSummary> findByUserId(Long userId);
}
