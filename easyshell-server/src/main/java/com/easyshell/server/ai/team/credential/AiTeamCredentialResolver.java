package com.easyshell.server.ai.team.credential;

import com.easyshell.server.ai.team.model.CredentialReference;
import com.easyshell.server.ai.team.model.CredentialResolver;
import com.easyshell.server.util.CryptoUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AiTeamCredentialResolver implements CredentialResolver {
    private final AiTeamCredentialRepository credentials;
    private final CryptoUtils crypto;

    @Override
    @Transactional(readOnly = true)
    public String resolveExact(CredentialReference expected) {
        if (expected == null) throw unavailable();
        var row = credentials.findExact(AiTeamCredentialWriter.OPENAI_KEY,
                expected.opaqueReference(), expected.version()).orElseThrow(AiTeamCredentialResolver::unavailable);
        if (!AiTeamCredentialWriter.OPENAI_KEY.equals(row.getConfigKey())
                || !expected.opaqueReference().equals(row.getCredentialRef())
                || !expected.version().equals(row.getCredentialVersion())
                || row.getCiphertext() == null || row.getCiphertext().isBlank()) throw unavailable();
        String plaintext;
        try {
            plaintext = crypto.decrypt(row.getCiphertext());
        } catch (RuntimeException ignored) {
            // Provider/crypto exceptions can contain credential material: never retain their causes.
            throw unavailable();
        }
        if (plaintext == null || plaintext.isBlank()) throw unavailable();
        return plaintext;
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("FIXED_CREDENTIAL_UNAVAILABLE");
    }
}
