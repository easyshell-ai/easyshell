package com.easyshell.server.ai.team.credential;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface AiTeamCredentialRepository extends JpaRepository<AiTeamCredentialMetadata, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from AiTeamCredentialMetadata m where m.configKey = :key")
    Optional<AiTeamCredentialMetadata> lockByConfigKey(@Param("key") String key);

    /** One database statement reads the version and its corresponding ciphertext together. */
    @Query(value = """
            SELECT m.config_key AS configKey, m.credential_ref AS credentialRef,
                   m.credential_version AS credentialVersion, c.config_value AS ciphertext
            FROM ai_team_credential_metadata m
            JOIN system_config c ON c.config_key = m.config_key
            WHERE m.config_key = :key AND m.credential_ref = :reference
              AND m.credential_version = :version
            """, nativeQuery = true)
    Optional<ExactCredential> findExact(@Param("key") String key, @Param("reference") String reference,
                                        @Param("version") String version);

    interface ExactCredential {
        String getConfigKey();
        String getCredentialRef();
        String getCredentialVersion();
        String getCiphertext();
    }
}
