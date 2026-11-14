package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.TopicState;

@Getter @Setter @NoArgsConstructor @Entity @Table(name = "ai_team_topic")
public class AiTeamTopic {
    @Id @Column(length = 64, updatable = false) private String id;
    @Column(name = "session_id", nullable = false, length = 64, updatable = false) private String sessionId;
    @Column(nullable = false, length = 128) private String title;
    @Column(name = "coordinator_participant_id", nullable = false, length = 64) private String coordinatorParticipantId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private TopicState state;
    @Column(nullable = false) private Long revision = 0L;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false, updatable = false) private LocalDateTime createdAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "updated_at", nullable = false) private LocalDateTime updatedAt;
}
