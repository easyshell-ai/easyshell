package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name = "ai_team_participant")
public class AiTeamParticipant {
    @Id @Column(length = 64, updatable = false) private String id;
    @Column(name = "session_id", nullable = false, length = 64, updatable = false) private String sessionId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16, updatable = false) private ParticipantKind kind;
    @Column(name = "user_id", updatable = false) private Long userId;
    @Column(name = "agent_identity_id", length = 64, updatable = false) private String agentIdentityId;
    @Enumerated(EnumType.STRING) @Column(name = "agent_identity_kind", length = 16, updatable = false) private IdentityKind agentIdentityKind;
    @Column(name = "resource_agent_id", length = 64, updatable = false) private String resourceAgentId;
    @Column(name = "template_ref", length = 64, updatable = false) private String templateRef;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) private ParticipantRole role;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private ParticipantState state;
    @Column(name = "display_name_snapshot", nullable = false, length = 128, updatable = false) private String displayNameSnapshot;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "joined_at", nullable = false, updatable = false) private LocalDateTime joinedAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "left_at") private LocalDateTime leftAt;
    @Column(nullable = false) private Long revision = 0L;
    @Column(name = "active_user_id", insertable = false, updatable = false) private Long activeUserId;
    @Column(name = "active_agent_identity_id", length = 64, insertable = false, updatable = false) private String activeAgentIdentityId;
}
