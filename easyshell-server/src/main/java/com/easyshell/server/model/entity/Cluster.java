package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "cluster")
public class Cluster extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "appearance_icon", length = 16)
    private String appearanceIcon;

    @Column(name = "appearance_color", length = 16)
    private String appearanceColor;

    // JDBC membership service owns updates; stale managed metadata must never reset the counter.
    @Column(name = "membership_revision", nullable = false, updatable = false)
    private long membershipRevision = 1;
}
