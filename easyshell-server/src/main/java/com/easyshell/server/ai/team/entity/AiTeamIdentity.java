package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name = "ai_team_identity")
public class AiTeamIdentity {
    @Id @Column(length = 64, updatable = false) private String id;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16, updatable = false) private IdentityKind kind;
    @Column(name = "registration_key", nullable = false, length = 128, updatable = false) private String registrationKey;
    @Column(name = "resource_agent_id", length = 64, updatable = false) private String resourceAgentId;
    @Column(name = "template_ref", length = 64) private String templateRef;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private IdentityState state;
    @Column(name = "display_name", nullable = false, length = 128) private String displayName;
    @Column(nullable = false) private Long revision = 0L;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false, updatable = false) private LocalDateTime createdAt;
}
