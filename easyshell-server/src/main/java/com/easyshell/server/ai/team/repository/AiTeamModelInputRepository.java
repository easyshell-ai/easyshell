package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamModelInput;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
public interface AiTeamModelInputRepository extends JpaRepository<AiTeamModelInput,String> {
    Optional<AiTeamModelInput> findBySessionIdAndId(String sessionId,String id);
    /** Compatibility lookup is explicitly SINGLE; B3 callers must select a phase. */
    @org.springframework.data.jpa.repository.Query("select i from AiTeamModelInput i where i.sessionId=:sessionId and i.workItemId=:workItemId and i.modelPhase=com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase.SINGLE")
    Optional<AiTeamModelInput> findBySessionIdAndWorkItemId(@org.springframework.data.repository.query.Param("sessionId") String sessionId,@org.springframework.data.repository.query.Param("workItemId") String workItemId);
    Optional<AiTeamModelInput> findBySessionIdAndWorkItemIdAndModelPhase(String sessionId,String workItemId,com.easyshell.server.ai.team.entity.TeamTypes.ModelPhase modelPhase);
}
