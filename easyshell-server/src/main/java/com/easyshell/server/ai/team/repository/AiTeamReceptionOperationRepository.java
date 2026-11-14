package com.easyshell.server.ai.team.repository;
import com.easyshell.server.ai.team.entity.AiTeamReceptionOperation;
import com.easyshell.server.ai.team.entity.TeamTypes.OperationType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.Optional;
public interface AiTeamReceptionOperationRepository extends JpaRepository<AiTeamReceptionOperation, String> {
    Optional<AiTeamReceptionOperation> findByRequesterUserIdAndOperationTypeAndSessionIdAndIdempotencyKeyDigest(
            Long userId, OperationType operationType, String sessionId, String digest);
    Optional<AiTeamReceptionOperation> findBySessionIdAndId(String sessionId, String id);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AiTeamReceptionOperation r where r.sessionId = :sessionId and r.id = :id")
    Optional<AiTeamReceptionOperation> findBySessionIdAndIdForUpdate(@Param("sessionId") String sessionId, @Param("id") String id);
}
