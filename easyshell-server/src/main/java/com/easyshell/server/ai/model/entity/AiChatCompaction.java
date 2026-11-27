package com.easyshell.server.ai.model.entity;

import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * A durable summary checkpoint for the model context of one chat session.
 *
 * <p>This table never replaces or deletes {@code ai_chat_message}. It records which older
 * messages were summarized ({@code coveredFromMessageId}..{@code coveredToMessageId}) and the
 * first message that must still be replayed verbatim ({@code keepFromMessageId}). Only the
 * latest COMPLETED row participates in context reconstruction. {@code nativePayload} is
 * reserved for a future provider-native checkpoint and is intentionally unused.</p>
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "ai_chat_compaction", indexes = {
        @Index(name = "idx_ai_chat_compaction_session_status", columnList = "session_id,status,id"),
        @Index(name = "idx_ai_chat_compaction_session_created", columnList = "session_id,created_at")
})
public class AiChatCompaction extends BaseEntity {

    /** RUNNING / COMPLETED / FAILED */
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";

    /** AUTO / MANUAL */
    public static final String REASON_AUTO = "AUTO";
    public static final String REASON_MANUAL = "MANUAL";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(nullable = false, length = 16)
    private String reason;

    @Lob
    @Column(columnDefinition = "MEDIUMTEXT")
    private String summary;

    @Column(name = "keep_from_message_id")
    private Long keepFromMessageId;

    @Column(name = "covered_from_message_id")
    private Long coveredFromMessageId;

    @Column(name = "covered_to_message_id")
    private Long coveredToMessageId;

    @Column(length = 64)
    private String provider;

    @Column(length = 128)
    private String model;

    /** Reserved for provider-native replacement windows; summary compaction leaves it null. */
    @Lob
    @Column(name = "native_payload", columnDefinition = "MEDIUMTEXT")
    private String nativePayload;

    @Column(name = "tokens_before")
    private Integer tokensBefore;

    @Column(name = "tokens_after")
    private Integer tokensAfter;

    @Column(length = 1000)
    private String error;

    @Version
    @Column(nullable = false)
    private Long version;
}
