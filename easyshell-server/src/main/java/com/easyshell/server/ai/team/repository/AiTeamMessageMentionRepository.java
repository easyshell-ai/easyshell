package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamMessageMention;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
public interface AiTeamMessageMentionRepository extends JpaRepository<AiTeamMessageMention, AiTeamMessageMention.Key> {
    List<AiTeamMessageMention> findBySessionIdAndMessageIdOrderByOrdinalAsc(String sessionId, Long messageId);
}
