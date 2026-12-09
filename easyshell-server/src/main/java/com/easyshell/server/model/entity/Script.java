package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.DynamicUpdate;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@Entity
@DynamicUpdate
@Table(name = "script")
public class Script extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    @Lob
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String content;

    @Column(name = "script_type", nullable = false, length = 32)
    private String scriptType = "shell";

    @Convert(converter = ScriptSupportedOSConverter.class)
    @Column(name = "supported_os", nullable = false, length = 1055)
    private List<String> supportedOS = List.of();

    @Column(name = "is_public", nullable = false)
    private Boolean isPublic = true;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(nullable = false)
    private Integer version = 1;

    @Column(name = "is_template", nullable = false)
    private Boolean isTemplate = false;
}
