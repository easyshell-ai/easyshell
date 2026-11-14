package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamWorkItem;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.*;
public interface AiTeamWorkItemRepository extends JpaRepository<AiTeamWorkItem,String> {
    Optional<AiTeamWorkItem> findBySessionIdAndId(String sessionId,String id);
    List<AiTeamWorkItem> findBySessionIdAndParentWorkItemIdOrderByChildSlotAsc(String sessionId,String parentWorkItemId);
    List<AiTeamWorkItem> findBySessionIdAndTopicIdOrderByCreatedAtAscIdAsc(String sessionId,String topicId);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from AiTeamWorkItem w where w.sessionId=:sessionId and w.id=:id")
    Optional<AiTeamWorkItem> findBySessionIdAndIdForUpdate(@Param("sessionId") String sessionId,@Param("id") String id);
}
