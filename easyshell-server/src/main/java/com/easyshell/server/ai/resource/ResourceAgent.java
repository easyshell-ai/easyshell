package com.easyshell.server.ai.resource;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/** Persistent identity; resource binding and template reference never change after creation. */
@Entity
@Table(name = "resource_ai_agent", uniqueConstraints = @UniqueConstraint(name = "uk_resource_ai_identity",
        columnNames = {"resource_type", "resource_id", "resource_generation"}))
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class ResourceAgent {
    @Id @Column(length = 64)
    private String id;
    @Enumerated(EnumType.STRING) @Column(name = "resource_type", nullable = false, length = 16, updatable = false)
    private ResourceType resourceType;
    @Column(name = "resource_id", nullable = false, length = 64, updatable = false)
    private String resourceId;
    @Column(name = "resource_generation", nullable = false, updatable = false)
    private long resourceGeneration;
    @Column(name = "display_name", nullable = false, length = 128)
    private String displayName;
    @Column(name = "template_key", nullable = false, length = 50, updatable = false)
    private String templateKey;
    @Column(nullable = false)
    private boolean archived;
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    ResourceAgent(ResourceType type, String resourceId, long generation, String displayName, String templateKey) {
        if (type == null || resourceId == null || resourceId.isBlank()
                || (type == ResourceType.HOST ? generation <= 0 : generation != 0)) {
            throw new IllegalArgumentException("Invalid resource identity");
        }
        this.id = UUID.randomUUID().toString();
        this.resourceType = type;
        this.resourceId = resourceId;
        this.resourceGeneration = generation;
        this.displayName = displayName;
        this.templateKey = templateKey;
        this.createdAt = LocalDateTime.now();
    }

    void archive() { archived = true; }

    /** Detached JDBC qualification projection; never attach/save this instance. */
    static ResourceAgent currentView(String id, ResourceType type, String resourceId, long generation,
                                     String displayName, String templateKey, boolean archived) {
        var view = new ResourceAgent();
        view.id = id; view.resourceType = type; view.resourceId = resourceId;
        view.resourceGeneration = generation; view.displayName = displayName;
        view.templateKey = templateKey; view.archived = archived;
        return view;
    }
}
