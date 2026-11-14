package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamCall;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface AiTeamCallRepository extends JpaRepository<AiTeamCall,String> {
    Optional<AiTeamCall> findBySessionIdAndId(String sessionId,String id);
    List<AiTeamCall> findBySessionIdAndRunIdOrderByCreatedAtAscIdAsc(String sessionId,String runId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from AiTeamCall c where c.sessionId=:sessionId and c.id=:id")
    Optional<AiTeamCall> findBySessionIdAndIdForUpdate(@Param("sessionId") String sessionId,@Param("id") String id);
}
