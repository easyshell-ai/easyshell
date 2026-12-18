package com.easyshell.server.ai.attachment.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import java.time.LocalDateTime;

/** Storage paths are derived from the opaque id, never accepted from clients or persisted. */
@Entity
@Table(name = "ai_chat_attachment")
@Getter
@Setter
@NoArgsConstructor
public class AiChatAttachment {
    @Id
    @Column(length = 36)
    private String id;
    /** Reuses point directly to the uploader's immutable original blob. */
    @Column(name = "source_id", length = 36)
    private String sourceId;

    public String storageId() {
        return sourceId == null ? id : sourceId;
    }
    @Column(name = "original_name", nullable = false, length = 255)
    private String originalName;
    @Column(name = "media_type", nullable = false, length = 100)
    private String mediaType;
    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;
    @Column(name = "uploader_user_id", nullable = false)
    private Long uploaderUserId;
    @Column(name = "session_id", length = 64)
    private String sessionId;
    @Column(name = "message_id")
    private Long messageId;
    @Lob
    @Column(name = "extracted_text", nullable = false, columnDefinition = "MEDIUMTEXT")
    private String extractedText;
    @Column(name = "parse_status", length = 32)
    private String parseStatus;
    @Column(name = "text_pages")
    private Integer textPages;
    @Column(name = "total_pages")
    private Integer totalPages;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
