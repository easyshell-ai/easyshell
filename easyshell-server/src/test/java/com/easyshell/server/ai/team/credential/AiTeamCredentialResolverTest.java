package com.easyshell.server.ai.team.credential;

import com.easyshell.server.ai.team.model.CredentialReference;
import com.easyshell.server.util.CryptoUtils;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiTeamCredentialResolverTest {
    private final AiTeamCredentialRepository credentials = mock(AiTeamCredentialRepository.class);
    private final CryptoUtils crypto = mock(CryptoUtils.class);
    private final AiTeamCredentialResolver resolver = new AiTeamCredentialResolver(credentials, crypto);
    private final CredentialReference expected = new CredentialReference(
            "00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002");

    @Test void resolvesOnlyExactJoinedCredential() {
        var row = matchingRow();
        when(crypto.decrypt("synthetic-ciphertext")).thenReturn("synthetic-only");
        assertEquals("synthetic-only", resolver.resolveExact(expected));
        verify(credentials).findExact(AiTeamCredentialWriter.OPENAI_KEY, expected.opaqueReference(), expected.version());
        verifyNoMoreInteractions(credentials);
        verify(crypto).decrypt(row.getCiphertext());
    }

    @Test void unknownOrRotatedVersionNeverDecryptsOrFallsBack() {
        assertUnavailable(() -> resolver.resolveExact(expected));
        assertUnavailable(() -> resolver.resolveExact(null));
        verifyNoInteractions(crypto);
    }

    @Test void unsupportedKeyMismatchedIdentityAndEmptyCiphertextNeverDecrypt() {
        for (String invalid : new String[]{"key", "ref", "version", "ciphertext"}) {
            var row = matchingRow();
            switch (invalid) {
                case "key" -> when(row.getConfigKey()).thenReturn("ai.anthropic.api-key");
                case "ref" -> when(row.getCredentialRef()).thenReturn("other-ref");
                case "version" -> when(row.getCredentialVersion()).thenReturn(null);
                case "ciphertext" -> when(row.getCiphertext()).thenReturn("");
            }
            assertUnavailable(() -> resolver.resolveExact(expected));
        }
        verifyNoInteractions(crypto);
    }

    @Test void decryptFailuresAndBlankSecretsExposeNoCauseOrCredentialMaterial() {
        matchingRow();
        when(crypto.decrypt("synthetic-ciphertext")).thenThrow(new IllegalStateException("synthetic-sensitive-detail"));
        assertUnavailable(() -> resolver.resolveExact(expected));
        doReturn(" ").when(crypto).decrypt("synthetic-ciphertext");
        assertUnavailable(() -> resolver.resolveExact(expected));
    }

    @Test void paddedMaskIsReturnedVerbatimWithoutClaimingProviderValidity() {
        matchingRow();
        when(crypto.decrypt("synthetic-ciphertext")).thenReturn(" *** ");
        assertEquals(" *** ", resolver.resolveExact(expected));
    }

    private AiTeamCredentialRepository.ExactCredential matchingRow() {
        var row = mock(AiTeamCredentialRepository.ExactCredential.class);
        when(row.getConfigKey()).thenReturn(AiTeamCredentialWriter.OPENAI_KEY);
        when(row.getCredentialRef()).thenReturn(expected.opaqueReference());
        when(row.getCredentialVersion()).thenReturn(expected.version());
        when(row.getCiphertext()).thenReturn("synthetic-ciphertext");
        when(credentials.findExact(AiTeamCredentialWriter.OPENAI_KEY, expected.opaqueReference(), expected.version()))
                .thenReturn(Optional.of(row));
        return row;
    }

    private static void assertUnavailable(org.junit.jupiter.api.function.Executable call) {
        var failure = assertThrows(IllegalStateException.class, call);
        assertEquals("FIXED_CREDENTIAL_UNAVAILABLE", failure.getMessage());
        assertNull(failure.getCause());
    }
}
