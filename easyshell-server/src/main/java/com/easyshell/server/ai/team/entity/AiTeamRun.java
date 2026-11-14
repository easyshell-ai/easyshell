package com.easyshell.server.ai.team.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;
import com.easyshell.server.ai.team.entity.TeamTypes.*;

@Getter @Setter @NoArgsConstructor @Entity @Table(name="ai_team_run")
public class AiTeamRun {
    @Id @Column(length=64,updatable=false) private String id;
    @Column(name="session_id",nullable=false,length=64,updatable=false) private String sessionId;
    @Column(name="topic_id",nullable=false,length=64,updatable=false) private String topicId;
    @Column(name="work_item_id",nullable=false,length=64,updatable=false) private String workItemId;
    @Column(nullable=false,updatable=false) private Integer attempt;
    @Enumerated(EnumType.STRING) @Column(nullable=false,length=16) private ExecutionState state;
    @Enumerated(EnumType.STRING) @Column(length=16) private ExecutionOutcome outcome;
    @Column(nullable=false) private Long revision = 0L;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="created_at",nullable=false,updatable=false) private LocalDateTime createdAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="started_at") private LocalDateTime startedAt;
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.LOCAL_DATE_TIME)
    @Column(name="finished_at") private LocalDateTime finishedAt;
    @Lob @Column(name="pending_refs_json",columnDefinition="MEDIUMTEXT") private String pendingRefsJson;
    @Column(name="active_work_item_id",length=64,insertable=false,updatable=false) private String activeWorkItemId;
}
