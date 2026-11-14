package com.easyshell.server.ai.team.credential;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AiTeamCredentialWriter {
    public static final String OPENAI_KEY = "ai.openai.api-key";
    private final AiTeamCredentialRepository credentials;
    private final SystemConfigRepository configs;
    private final CryptoUtils crypto;

    /** Joins the configuration/audit transaction; cannot create an independently committed version. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void writeOpenAiKey(String plaintext) {
        if (plaintext == null || "***".equals(plaintext)) return;
        AiTeamCredentialMetadata metadata = credentials.lockByConfigKey(OPENAI_KEY)
                .orElseThrow(() -> new IllegalStateException("CREDENTIAL_METADATA_UNAVAILABLE"));
        if (!OPENAI_KEY.equals(metadata.getConfigKey()) || metadata.getCredentialRef() == null
                || metadata.getCredentialRef().isBlank()) {
            throw new IllegalStateException("CREDENTIAL_METADATA_UNAVAILABLE");
        }
        SystemConfig config = configs.findByConfigKey(OPENAI_KEY).orElseGet(() -> {
            SystemConfig created = new SystemConfig();
            created.setConfigKey(OPENAI_KEY);
            created.setConfigGroup("ai");
            return created;
        });
        boolean cleared = plaintext.isEmpty();
        config.setConfigValue(cleared ? "" : crypto.encrypt(plaintext));
        metadata.setCredentialVersion(cleared ? null : UUID.randomUUID().toString());
        configs.save(config);
        credentials.save(metadata);
    }
}
