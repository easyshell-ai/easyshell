package com.easyshell.server.ai.model.entity;

import com.easyshell.server.model.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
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

    /** Navigation/history grouping only; never an execution scope or authorization grant. */
    @Column(name = "workspace_cluster_id", updatable = false)
    private Long workspaceClusterId;

    @Column(name = "resource_agent_id", length = 64, updatable = false)
    private String resourceAgentId;

    /** Independent historical review. This reference never authorizes an operation on the incident. */
    @Column(name = "review_incident_ref", length = 32, updatable = false)
    private String reviewIncidentRef;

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

    @Column(name = "title_pending", nullable = false)
    private boolean titlePending;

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

    @Column(name = "archived_at")
    private LocalDateTime archivedAt;
}
