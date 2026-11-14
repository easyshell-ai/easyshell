package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.io.Serializable;
import com.easyshell.server.ai.team.entity.TeamTypes.MentionPurpose;

@Getter @Setter @NoArgsConstructor @Entity @IdClass(AiTeamMessageMention.Key.class)
@Table(name = "ai_team_message_mention")
public class AiTeamMessageMention {
    @Id @Column(name = "message_id", updatable = false) private Long messageId;
    @Id @Column(name = "participant_id", length = 64, updatable = false) private String participantId;
    @Column(name = "session_id", nullable = false, length = 64, updatable = false) private String sessionId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16, updatable = false) private MentionPurpose purpose;
    @Column(nullable = false, updatable = false) private Integer ordinal;

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Key implements Serializable {
        private Long messageId;
        private String participantId;
    }
}
