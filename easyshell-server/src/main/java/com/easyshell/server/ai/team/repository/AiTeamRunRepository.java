package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamRun;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface AiTeamRunRepository extends JpaRepository<AiTeamRun,String> {
    Optional<AiTeamRun> findBySessionIdAndId(String sessionId,String id);
    List<AiTeamRun> findBySessionIdAndWorkItemIdOrderByAttemptAsc(String sessionId,String workItemId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AiTeamRun r where r.sessionId=:sessionId and r.id=:id")
    Optional<AiTeamRun> findBySessionIdAndIdForUpdate(@Param("sessionId") String sessionId,@Param("id") String id);
}
