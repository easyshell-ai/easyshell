package com.easyshell.server.ai.model.entity;

import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "ai_chat_message", indexes = {
        @Index(name = "idx_session_id", columnList = "session_id")
})
public class AiChatMessage extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    /**
     * user, assistant, system, tool
     */
    @Column(nullable = false, length = 16)
    private String role;

    @Lob
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String content;

    @Column(name = "tool_call_id", length = 128)
    private String toolCallId;

    @Column(name = "tool_name", length = 64)
    private String toolName;

    /**
     * JSON string storing execution process data (plan, thinkingLog, toolCalls).
     * Only populated for assistant messages after streaming completes.
     */
    @Lob
    @Column(name = "process_data", columnDefinition = "MEDIUMTEXT")
    private String processData;

    /**
     * Trusted tool-result projections collected by server execution for this message.
     * Written with the message on insert; client process-data updates must never populate it.
     */
    @Lob
    @Column(name = "server_tool_results_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverToolResultsJson;

    @com.fasterxml.jackson.annotation.JsonProperty(value = "toolResults", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> getToolResults() {
        return com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult.readServerColumn(serverToolResultsJson);
    }

    @Column(name = "message_seq", updatable = false)
    private Long messageSeq;
    @Column(name = "topic_id", length = 64, updatable = false)
    private String topicId;
    @Enumerated(EnumType.STRING)
    @Column(length = 32, updatable = false)
    private MessageKind kind;
    @Column(name = "reply_to_message_id", updatable = false)
    private Long replyToMessageId;
    @Column(name = "initiator_user_id", updatable = false)
    private Long initiatorUserId;
    @Column(name = "payload_schema_version", updatable = false)
    private Integer payloadSchemaVersion;
    @Lob
    @Column(name = "payload_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    private String payloadJson;
    @Enumerated(EnumType.STRING)
    @Column(name = "sender_kind", length = 16, updatable = false)
    private ActorKind senderKind;
    @Column(name = "sender_user_id", updatable = false)
    private Long senderUserId;
    @Column(name = "sender_participant_id", length = 64, updatable = false)
    private String senderParticipantId;
    @Column(name = "sender_agent_identity_id", length = 64, updatable = false)
    private String senderAgentIdentityId;
    @Enumerated(EnumType.STRING)
    @Column(name = "sender_producer", length = 32, updatable = false)
    private Producer senderProducer;
    @Column(name = "sender_display_name_snapshot", length = 128, updatable = false)
    private String senderDisplayNameSnapshot;
    @Enumerated(EnumType.STRING)
    @Column(name = "provenance_type", length = 32, updatable = false)
    private ProvenanceType provenanceType;
    @Column(name = "reception_operation_id", length = 64, updatable = false)
    private String receptionOperationId;
    @Column(name = "source_event_id", length = 64, updatable = false)
    private String sourceEventId;
    @Column(name = "legacy_message_id", updatable = false)
    private Long legacyMessageId;
    @Column(name="work_item_id",length=64,updatable=false)
    private String workItemId;
    @Column(name="run_id",length=64,updatable=false)
    private String runId;
    @Column(name="call_id",length=64,updatable=false)
    private String callId;
    @Column(name="consultation_call_id",length=64,updatable=false)
    private String consultationCallId;
}
