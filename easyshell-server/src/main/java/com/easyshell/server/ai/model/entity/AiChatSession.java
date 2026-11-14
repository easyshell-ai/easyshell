package com.easyshell.server.ai.model.entity;

import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.easyshell.server.ai.team.entity.TeamTypes.SessionMode;
import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "ai_chat_session")
public class AiChatSession extends BaseEntity {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "resource_agent_id", length = 64, updatable = false)
    private String resourceAgentId;

    public void setResourceAgentId(String resourceAgentId) {
        if (this.resourceAgentId != null && !this.resourceAgentId.equals(resourceAgentId)) {
            throw new IllegalStateException("Session resource binding cannot be changed");
        }
        this.resourceAgentId = resourceAgentId;
    }

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(nullable = false, length = 128)
    private String title;

    @Column(length = 32)
    private String provider;

    @Column(name = "message_count", nullable = false)
    private Integer messageCount = 0;

    @Column(name = "parent_session_id", length = 64)
    private String parentSessionId;

    @Column(name = "agent_name", length = 50)
    private String agentName;

    @Column(name = "summary_generated")
    private Boolean summaryGenerated = false;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private SessionMode mode = SessionMode.DIRECT;

    @Column(name = "coordinator_participant_id", length = 64)
    private String coordinatorParticipantId;

    @Column(nullable = false)
    private Long revision = 0L;

    @Column(name = "archived_at")
    private LocalDateTime archivedAt;

    @Column(name = "last_message_seq", nullable = false)
    private Long lastMessageSeq = 0L;

    @Column(name = "last_event_seq", nullable = false)
    private Long lastEventSeq = 0L;

    @Column(name = "team_schema_version")
    private Integer teamSchemaVersion;

    @Column(name = "team_enabled_at")
    private LocalDateTime teamEnabledAt;
    @Enumerated(EnumType.STRING)
    @Column(name="runtime_mode",nullable=false,length=32,updatable=false)
    private com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode runtimeMode = com.easyshell.server.ai.team.entity.TeamTypes.RuntimeMode.ROOT_ONLY;
}
