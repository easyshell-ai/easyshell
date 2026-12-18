package com.easyshell.server.ai.model.entity;

import com.easyshell.server.ai.service.ChatMessageServerSegments;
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

    /** Server-originated reference material, never a human instruction or a system prompt. */
    public static final String BACKGROUND = "background";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    /**
     * user, assistant, system, tool, background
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
     * Background reports carry their delivery references here.
     */
    @Lob
    @Column(name = "process_data", columnDefinition = "MEDIUMTEXT")
    private String processData;

    /** Legacy tool rows can store the result in content rather than a separate segment. */
    public String getContent() {
        return ChatMessageServerSegments.displayResult(toolName, content);
    }

    public String getProcessData() {
        // System rows carry trusted delegation snapshots, not display traces.
        return "system".equals(role) ? processData : ChatMessageServerSegments.displayProcessData(toolName, processData);
    }

    /**
     * Trusted tool-result projections collected by server execution for this message.
     * Written with the message on insert; client process-data updates must never populate it.
     */
    @Lob
    @Column(name = "server_tool_results_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverToolResultsJson;

    /** Immutable server capture for historical display, never a scope or dispatch proof. */
    @Lob
    @Column(name = "server_target_refs_json", columnDefinition = "MEDIUMTEXT", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String serverTargetRefsJson;

    @com.fasterxml.jackson.annotation.JsonProperty(value = "refs", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<com.easyshell.server.ai.model.vo.ChatTargetRef> getRefs() {
        return com.easyshell.server.ai.model.vo.ChatTargetRef.readServerColumn(serverTargetRefsJson);
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "toolResults", access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public java.util.List<com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult> getToolResults() {
        return com.easyshell.server.ai.orchestrator.TrustedWorkflowDraftResult.readServerColumn(serverToolResultsJson);
    }

    @Transient
    private Long messageSeq;
    @Transient
    private String topicId;
    @Transient
    private MessageKind kind;
    @Transient
    private Long replyToMessageId;
    @Transient
    private Long initiatorUserId;
    @Transient
    private Integer payloadSchemaVersion;
    @Transient
    private String payloadJson;
    @Transient
    private ActorKind senderKind;
    @Transient
    private Long senderUserId;
    @Transient
    private String senderParticipantId;
    @Transient
    private String senderAgentIdentityId;
    @Transient
    private Producer senderProducer;
    @Transient
    private String senderDisplayNameSnapshot;
    @Transient
    private ProvenanceType provenanceType;
    @Transient
    private String receptionOperationId;
    @Transient
    private String sourceEventId;
    @Transient
    private Long legacyMessageId;
    @Transient
    private String workItemId;
    @Transient
    private String runId;
    @Transient
    private String callId;
    @Transient
    private String consultationCallId;
}
