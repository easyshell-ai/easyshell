package com.easyshell.server.model.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "host_credential")
public class HostCredential extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String ip;

    @Column(name = "ssh_port", nullable = false)
    private Integer sshPort = 22;

    @Column(name = "ssh_username", nullable = false, length = 64)
    private String sshUsername;

    /**
     * AES-256-CBC encrypted SSH password (Base64 encoded)
     */
    @Column(name = "ssh_password_encrypted", length = 512)
    private String sshPasswordEncrypted;

    /**
     * Authentication type: password or key
     */
    @Column(name = "auth_type", nullable = false, length = 20)
    private String authType = "password";

    /**
     * AES-256-CBC encrypted SSH private key (Base64 encoded), used when authType=key
     */
    @Column(name = "ssh_private_key_encrypted", columnDefinition = "TEXT")
    private String sshPrivateKeyEncrypted;

    /**
     * Display name / alias for the host
     */
    @Column(name = "host_name", length = 128)
    private String hostName;

    /**
     * Associated agent ID after successful provisioning
     */
    @Column(name = "agent_id", length = 64)
    private String agentId;

    /**
     * PENDING, CONNECTING, UPLOADING, INSTALLING, STARTING, SUCCESS, FAILED
     */
    @Column(name = "provision_status", nullable = false, length = 40)
    private String provisionStatus = "SAVED";

    @Column(name = "provision_log", columnDefinition = "TEXT")
    private String provisionLog;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    // Mapped so isolated Hibernate create-drop contexts retain the migrated credential contract.
    @Column(name="archived_at")
    private java.time.LocalDateTime archivedAt;
    @Column(name="active_attempt_id",length=36)
    private String activeAttemptId;
    @Column(name="latest_attempt_id",length=36)
    private String latestAttemptId;
    @Column(name="target_revision",nullable=false)
    private Long targetRevision=1L;
    @Column(name="eligible_revision")
    private Long eligibleRevision;
    @Column(name="inspected_at")
    private java.time.LocalDateTime inspectedAt;

    /** SHA-256 hex of the pinned SSH host key; null until the first accepted connection. */
    @Column(name="host_key_sha256", length=64)
    private String hostKeySha256;

    /** Bound automatic-install allocation; the pending Agent row is created with it. */
    @Column(name="bootstrap_session_id", length=36)
    private String bootstrapSessionId;
}
