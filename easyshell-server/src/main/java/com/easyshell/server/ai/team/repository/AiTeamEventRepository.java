package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
public interface AiTeamEventRepository extends JpaRepository<AiTeamEvent, String> {
    List<AiTeamEvent> findBySessionIdAndSeqGreaterThanOrderBySeqAsc(String sessionId, Long seq, Pageable pageable);
    Optional<AiTeamEvent> findBySessionIdAndId(String sessionId, String id);
}
