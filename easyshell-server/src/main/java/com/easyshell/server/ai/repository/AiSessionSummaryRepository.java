package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiSessionSummary;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface AiSessionSummaryRepository extends JpaRepository<AiSessionSummary, Long> {

    Optional<AiSessionSummary> findBySessionId(String sessionId);

    boolean existsBySessionId(String sessionId);

    @Query("select case when count(s) > 0 then true else false end from AiSessionSummary s")
    boolean existsAny();

    List<AiSessionSummary> findByEmbeddingIdIn(Collection<String> embeddingIds);

    List<AiSessionSummary> findByUserIdOrderByCreatedAtDesc(Long userId);
}
