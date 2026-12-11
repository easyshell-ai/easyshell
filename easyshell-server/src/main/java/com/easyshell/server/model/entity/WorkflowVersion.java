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
@Table(name = "workflow_version", uniqueConstraints = {
    @UniqueConstraint(name = "uk_wv_workflow_version", columnNames = {"workflow_id", "version"})
})
public class WorkflowVersion extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Application-level reference to workflow.id, with no foreign key. */
    @Column(name = "workflow_id", nullable = false)
    private Long workflowId;

    @Column(nullable = false)
    private Integer version;

    /** Base version supplied when saving a draft. A conflict returns 409 VERSION_CONFLICT. */
    @Column(name = "base_version", nullable = false)
    private Integer baseVersion = 0;

    /** Published definition JSON. The row is immutable and holds execution fingerprint component 1 (§7.2.1). */
    @Lob
    @Column(name = "definition_json", nullable = false, columnDefinition = "MEDIUMTEXT")
    private String definitionJson;

    /** SHA-256 of definition_json, used for comparisons in replay (M3) and diffs. */
    @Column(name = "definition_sha256", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String definitionSha256;

    @Column(length = 512)
    private String changelog;

    @Column(name = "is_valid", nullable = false)
    private Boolean isValid = false;

    /** Estimated LOW, MEDIUM, HIGH, or BANNED risk before interpolation (G-16: label it as an estimate in the UI). */
    @Column(name = "estimated_risk", length = 16)
    private String estimatedRisk;

    @Column(name = "published_at")
    private LocalDateTime publishedAt;

    @Column(name = "published_by")
    private Long publishedBy;
}
