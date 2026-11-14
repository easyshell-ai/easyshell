package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamTopic;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
public interface AiTeamTopicRepository extends JpaRepository<AiTeamTopic, String> {
    List<AiTeamTopic> findBySessionIdOrderByCreatedAtAscIdAsc(String sessionId);
    Optional<AiTeamTopic> findBySessionIdAndId(String sessionId, String id);
}
