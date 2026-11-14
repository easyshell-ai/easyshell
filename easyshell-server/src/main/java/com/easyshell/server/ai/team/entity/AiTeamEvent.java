package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

/** Immutable business envelope; only delivery metadata may change. */
@Getter @Setter @NoArgsConstructor @Entity @Table(name = "ai_team_event")
public class AiTeamEvent {
    @Id @Column(length = 64, updatable = false) private String id;
    @Column(name = "session_id", nullable = false, length = 64, updatable = false) private String sessionId;
    @Column(nullable = false, updatable = false) private Long seq;
    @Column(name = "schema_version", nullable = false, updatable = false) private Integer schemaVersion;
    @Column(nullable = false, length = 64, updatable = false) private String type;
    @Column(name = "topic_id", length = 64, updatable = false) private String topicId;
    @Enumerated(EnumType.STRING) @Column(name = "actor_kind", nullable = false, length = 16, updatable = false) private ActorKind actorKind;
    @Column(name = "actor_user_id", updatable = false) private Long actorUserId;
    @Column(name = "actor_participant_id", length = 64, updatable = false) private String actorParticipantId;
    @Column(name = "actor_agent_identity_id", length = 64, updatable = false) private String actorAgentIdentityId;
    @Enumerated(EnumType.STRING) @Column(name = "actor_producer", length = 32, updatable = false) private Producer actorProducer;
    @Column(name = "actor_display_name_snapshot", length = 128, updatable = false) private String actorDisplayNameSnapshot;
    @Lob @Column(name = "payload_json", nullable = false, columnDefinition = "MEDIUMTEXT", updatable = false) private String payloadJson;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "occurred_at", nullable = false, updatable = false) private LocalDateTime occurredAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "published_at") private LocalDateTime publishedAt;
    @Column(name = "publish_attempts", nullable = false) private Integer publishAttempts = 0;
}
