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

    interface Binding {
        String getId();
        String getSourceId();
        String getSessionId();
        Long getMessageId();
        Long getUploaderUserId();
        String getOriginalName();
        String getMediaType();
        long getSizeBytes();
        String getParseStatus();
        Integer getTextPages();
        Integer getTotalPages();
    }

    /** Resolve only requested versions against the current branch, without materializing any LOBs. */
    @Query(value = """
            SELECT a.id, a.source_id, a.session_id, a.message_id, a.uploader_user_id,
                   a.original_name, a.media_type, a.size_bytes, a.parse_status, a.text_pages, a.total_pages
              FROM ai_chat_attachment a
              JOIN ai_chat_message m ON m.id=a.message_id AND m.session_id=a.session_id AND m.role='user'
              LEFT JOIN ai_chat_context_state c ON c.session_id=:session
             WHERE a.id IN (:ids) AND a.size_bytes>0
               AND ((c.session_id IS NULL AND a.session_id=:session) OR EXISTS (
                   SELECT 1 FROM ai_chat_context_entry e WHERE e.session_id=c.session_id AND e.revision=c.revision
                     AND e.source_session_id=a.session_id AND e.source_message_id=a.message_id))
               AND (a.source_id IS NULL OR EXISTS (
                   SELECT 1 FROM ai_chat_attachment s WHERE s.id=a.source_id AND s.source_id IS NULL
                     AND s.uploader_user_id=a.uploader_user_id AND s.size_bytes=a.size_bytes
                     AND s.media_type=a.media_type AND s.original_name=a.original_name))
            """, nativeQuery = true)
    List<Binding> activeBindings(@Param("session") String sessionId, @Param("ids") Collection<String> ids);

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
