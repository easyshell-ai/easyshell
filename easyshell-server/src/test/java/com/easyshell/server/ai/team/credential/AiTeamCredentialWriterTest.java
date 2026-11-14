package com.easyshell.server.ai.team.credential;

import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.util.CryptoUtils;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiTeamCredentialWriterTest {
    private final AiTeamCredentialRepository credentials = mock(AiTeamCredentialRepository.class);
    private final SystemConfigRepository configs = mock(SystemConfigRepository.class);
    private final CryptoUtils crypto = mock(CryptoUtils.class);
    private final AiTeamCredentialWriter writer = new AiTeamCredentialWriter(credentials, configs, crypto);

    @Test void absentOrMaskedValuesLeaveVersionAndConfigurationUntouched() {
        writer.writeOpenAiKey(null);
        writer.writeOpenAiKey("***");
        verifyNoInteractions(credentials, configs, crypto);
    }

    @Test void replacementLocksFirstAndIssuesFreshOpaqueVersionEvenForSameValue() {
        var metadata = metadata();
        when(credentials.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(metadata));
        when(crypto.encrypt("synthetic-only")).thenReturn("synthetic-ciphertext");
        writer.writeOpenAiKey("synthetic-only");
        String first = metadata.getCredentialVersion();
        assertDoesNotThrow(() -> UUID.fromString(first));
        writer.writeOpenAiKey("synthetic-only");
        assertNotEquals(first, metadata.getCredentialVersion());
        assertEquals("00000000-0000-4000-8000-000000000001", metadata.getCredentialRef());
        var order = inOrder(credentials, configs, crypto);
        order.verify(credentials).lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY);
        order.verify(configs).findByConfigKey(AiTeamCredentialWriter.OPENAI_KEY);
        order.verify(crypto).encrypt("synthetic-only");
        order.verify(configs).save(argThat(row -> "synthetic-ciphertext".equals(row.getConfigValue())));
        order.verify(credentials).save(metadata);
    }

    @Test void clearInvalidatesVersionWithoutEncryptingEmptyCredential() {
        var metadata = metadata();
        metadata.setCredentialVersion(UUID.randomUUID().toString());
        var config = new SystemConfig();
        config.setConfigKey(AiTeamCredentialWriter.OPENAI_KEY);
        config.setConfigValue("synthetic-old-ciphertext");
        when(credentials.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(metadata));
        when(configs.findByConfigKey(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(config));
        writer.writeOpenAiKey("");
        assertNull(metadata.getCredentialVersion());
        assertEquals("", config.getConfigValue());
        verifyNoInteractions(crypto);
        verify(credentials).save(metadata);
        verify(configs).save(config);
    }

    @Test void whitespaceAndPaddedMaskAreEncryptedVerbatimAndRotateWithoutTrimming() {
        var metadata = metadata();
        when(credentials.lockByConfigKey(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(metadata));
        var config = new SystemConfig();
        config.setConfigKey(AiTeamCredentialWriter.OPENAI_KEY);
        when(configs.findByConfigKey(AiTeamCredentialWriter.OPENAI_KEY)).thenReturn(Optional.of(config));
        String previousVersion = null;
        for (String value : new String[]{" ", "\t\n", " *** "}) {
            when(crypto.encrypt(value)).thenReturn("synthetic-sealed-" + value);
            writer.writeOpenAiKey(value);
            verify(crypto).encrypt(value);
            assertEquals("synthetic-sealed-" + value, config.getConfigValue());
            assertNotNull(metadata.getCredentialVersion());
            assertNotEquals(previousVersion, metadata.getCredentialVersion());
            previousVersion = metadata.getCredentialVersion();
        }
        verify(crypto, never()).encrypt("");
    }

    @Test void missingSeedFailsBeforeReadingOrEncryptingCredential() {
        assertEquals("CREDENTIAL_METADATA_UNAVAILABLE", assertThrows(IllegalStateException.class,
                () -> writer.writeOpenAiKey("synthetic-only")).getMessage());
        verifyNoInteractions(configs, crypto);
    }

    static AiTeamCredentialMetadata metadata() {
        var metadata = new AiTeamCredentialMetadata();
        metadata.setConfigKey(AiTeamCredentialWriter.OPENAI_KEY);
        metadata.setCredentialRef("00000000-0000-4000-8000-000000000001");
        return metadata;
    }
}
