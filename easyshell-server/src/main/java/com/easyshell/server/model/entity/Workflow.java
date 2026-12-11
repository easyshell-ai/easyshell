package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "workflow", indexes = {
    @Index(name = "idx_wf_category", columnList = "category"),
    @Index(name = "idx_wf_status_visibility", columnList = "status, visibility"),
    @Index(name = "idx_wf_created_by", columnList = "created_by")
})
public class Workflow extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    @Column(length = 50)
    private String category;

    /**
     * Lifecycle states: draft, published, and archived (soft-deleted, G-18).
     */
    @Column(nullable = false, length = 16)
    private String status = "draft";

    /**
     * Legacy visibility values: private meant creator-only and public meant
     * everyone. Lite access checks do not use this metadata.
     */
    @Column(name = "visibility", nullable = false, length = 16)
    private String visibility = "private";

    @Column(length = 32)
    private String source = "user";

    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    /** Application-level reference to workflow_version.id, without a foreign key. */
    @Column(name = "current_version_id")
    private Long currentVersionId;

    /**
     * Published version number. {@code currentVersionId} identifies the row whose version is displayed.
     *
     * <p>This {@code @Transient} field lets the list show a value such as {@code v3}
     * rather than a row ID. {@code WorkflowDefinitionService} fills it in batches on
     * reads because callers only have {@code current_version_id}. Null means the
     * workflow has never been published.</p>
     */
    @Transient
    private Integer currentVersion;

    @Column(name = "run_count", nullable = false)
    private Integer runCount = 0;

    @Column(name = "success_count", nullable = false)
    private Integer successCount = 0;

    @Column(name = "last_run_at")
    private LocalDateTime lastRunAt;
}
