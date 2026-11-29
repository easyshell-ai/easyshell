package com.easyshell.server.ai.repository;

import com.easyshell.server.ai.model.entity.AiChatCompaction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface AiChatCompactionRepository extends JpaRepository<AiChatCompaction, Long> {

    Optional<AiChatCompaction> findFirstBySessionIdOrderByIdDesc(String sessionId);

    Optional<AiChatCompaction> findFirstBySessionIdAndStatusOrderByIdDesc(String sessionId, String status);

    List<AiChatCompaction> findBySessionIdOrderByIdAsc(String sessionId);
}
