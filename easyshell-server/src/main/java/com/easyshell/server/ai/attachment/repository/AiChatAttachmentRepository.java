package com.easyshell.server.ai.attachment.repository;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AiChatAttachmentRepository extends JpaRepository<AiChatAttachment, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from AiChatAttachment a where a.id = :id")
    Optional<AiChatAttachment> findForUpdate(@Param("id") String id);
    List<AiChatAttachment> findByMessageIdOrderByCreatedAtAsc(Long messageId);

    List<AiChatAttachment> findByMessageIdInOrderByCreatedAtAsc(Collection<Long> messageIds);
}
