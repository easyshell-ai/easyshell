package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name = "ai_team_reception_operation")
public class AiTeamReceptionOperation {
    @Id @Column(length = 64, updatable = false) private String id;
    @Column(name = "session_id", nullable = false, length = 64, updatable = false) private String sessionId;
    @Column(name = "requester_user_id", nullable = false, updatable = false) private Long requesterUserId;
    @Enumerated(EnumType.STRING) @Column(name = "operation_type", nullable = false, length = 32, updatable = false) private OperationType operationType;
    @Column(name = "idempotency_key_digest", nullable = false, length = 64, updatable = false) private String idempotencyKeyDigest;
    @Column(name = "lookup_digest_version", nullable = false, updatable = false) private Integer lookupDigestVersion;
    @Column(name = "request_digest", nullable = false, length = 64, updatable = false) private String requestDigest;
    @Column(name = "request_digest_version", nullable = false, updatable = false) private Integer requestDigestVersion;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16) private ReceptionStatus status;
    @Column(name = "result_schema_version") private Integer resultSchemaVersion;
    @Lob @Column(name = "result_json", columnDefinition = "MEDIUMTEXT") private String resultJson;
    @Lob @Column(name = "error_json", columnDefinition = "MEDIUMTEXT") private String errorJson;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false, updatable = false) private LocalDateTime createdAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "updated_at", nullable = false) private LocalDateTime updatedAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "idempotency_expires_at", nullable = false, updatable = false) private LocalDateTime idempotencyExpiresAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "apply_deadline_at", nullable = false, updatable = false) private LocalDateTime applyDeadlineAt;
    @Column(nullable = false) private Long revision = 0L;
    @Column(name = "create_requester_user_id", insertable = false, updatable = false) private Long createRequesterUserId;
    @Column(name = "create_idempotency_key_digest", length = 64, insertable = false, updatable = false) private String createIdempotencyKeyDigest;
}
