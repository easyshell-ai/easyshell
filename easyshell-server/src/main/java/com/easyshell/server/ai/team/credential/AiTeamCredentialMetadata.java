package com.easyshell.server.ai.team.credential;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Credential identity only. Never contains credential material or a secret-derived digest. */
@Entity
@Table(name = "ai_team_credential_metadata")
@Getter
@Setter
@NoArgsConstructor
public class AiTeamCredentialMetadata {
    @Id
    @Column(name = "config_key", nullable = false, length = 128)
    private String configKey;

    @Column(name = "credential_ref", nullable = false, unique = true, length = 36)
    private String credentialRef;

    @Column(name = "credential_version", length = 36)
    private String credentialVersion;
}
