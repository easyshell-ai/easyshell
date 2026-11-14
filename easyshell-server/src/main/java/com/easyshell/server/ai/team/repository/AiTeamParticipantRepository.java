package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamParticipant;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
public interface AiTeamParticipantRepository extends JpaRepository<AiTeamParticipant, String> {
    List<AiTeamParticipant> findBySessionIdOrderByJoinedAtAscIdAsc(String sessionId);
    Optional<AiTeamParticipant> findBySessionIdAndId(String sessionId, String id);
}
