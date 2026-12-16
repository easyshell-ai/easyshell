package com.easyshell.server.ai.attachment.repository;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AiChatAttachmentRepository extends JpaRepository<AiChatAttachment, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from AiChatAttachment a where a.id = :id")
    Optional<AiChatAttachment> findForUpdate(@Param("id") String id);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AiChatAttachment> findBySourceIdAndMessageId(String sourceId, Long messageId);
    List<AiChatAttachment> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    List<AiChatAttachment> findByMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);

    @Query("select distinct coalesce(a.sourceId, a.id) from AiChatAttachment a where a.sessionId = :session")
    List<String> originalIdsForSession(@Param("session") String sessionId);

    @Query(value = "SELECT id FROM ai_chat_attachment WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<String> lockId(@Param("id") String id);

    @Modifying
    @Query("update AiChatAttachment a set a.sessionId = null, a.messageId = null "
            + "where a.sessionId = :session and a.sourceId is null")
    void detachOriginals(@Param("session") String sessionId);

    @Modifying
    @Query("delete from AiChatAttachment a where a.sessionId = :session and a.sourceId is not null")
    void deleteAliases(@Param("session") String sessionId);
}
