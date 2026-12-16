package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.User;
import com.easyshell.server.security.LiteUserAccess;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AttachmentServiceSshKeyTest {
    private static final String KEY = "-----BEGIN OPENSSH PRIVATE KEY-----\nsecret\n-----END OPENSSH PRIVATE KEY-----";
    private static final String ID = java.util.UUID.randomUUID().toString();

    private final AiChatAttachmentRepository repository = mock(AiChatAttachmentRepository.class);
    private final AiChatMessageRepository messages = mock(AiChatMessageRepository.class);
    private final LiteUserAccess users = mock(LiteUserAccess.class);
    private final AiSessionAccess sessions = mock(AiSessionAccess.class);
    private final AttachmentStorage storage = mock(AttachmentStorage.class);
    private final org.springframework.transaction.support.TransactionTemplate transactions =
            new org.springframework.transaction.support.TransactionTemplate(
                    mock(org.springframework.transaction.PlatformTransactionManager.class));
    private final AttachmentService service = new AttachmentService(repository, messages, users, sessions,
            new SensitiveDataFilter(), storage, mock(AttachmentParseProcess.class), transactions,
            mock(jakarta.persistence.EntityManager.class));

    private AiChatAttachment attachment() {
        AiChatAttachment attachment = new AiChatAttachment();
        attachment.setId(ID);
        attachment.setOriginalName("id_rsa");
        attachment.setMediaType("text/plain");
        attachment.setSizeBytes(KEY.getBytes(StandardCharsets.UTF_8).length);
        attachment.setUploaderUserId(1L);
        attachment.setSessionId("session-1");
        attachment.setMessageId(5L);
        attachment.setExtractedText("-----BEGIN PRIVATE KEY-----\n***\n-----END PRIVATE KEY-----");
        attachment.setCreatedAt(LocalDateTime.now());
        return attachment;
    }

    @Test
    void onlyTheUploaderCanReadTheRawKeyInsideTheBoundSession() throws Exception {
        when(users.requireActive(anyLong())).thenReturn(new User());
        when(repository.findById(ID)).thenReturn(Optional.of(attachment()));
        when(storage.read(ID, KEY.getBytes(StandardCharsets.UTF_8).length))
                .thenReturn(KEY.getBytes(StandardCharsets.UTF_8));

        var key = service.readSshPrivateKey(ID, "session-1", 1L);
        assertThat(key.name()).isEqualTo("id_rsa");
        assertThat(key.content()).isEqualTo(KEY);

        assertThatThrownBy(() -> service.readSshPrivateKey(ID, "session-2", 1L))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.readSshPrivateKey(ID, "session-1", 2L))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsUnsentNonKeyAndEncryptedMaterial() throws Exception {
        when(users.requireActive(anyLong())).thenReturn(new User());
        AiChatAttachment unsent = attachment();
        unsent.setMessageId(null);
        when(repository.findById(ID)).thenReturn(Optional.of(unsent));
        assertThatThrownBy(() -> service.readSshPrivateKey(ID, "session-1", 1L))
                .isInstanceOf(BusinessException.class);

        AiChatAttachment encrypted = attachment();
        encrypted.setSizeBytes(KEY.length());
        when(repository.findById(ID)).thenReturn(Optional.of(encrypted));
        when(storage.read(ID, KEY.length())).thenReturn(
                "-----BEGIN ENCRYPTED PRIVATE KEY-----\nsecret\n-----END ENCRYPTED PRIVATE KEY-----"
                        .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.readSshPrivateKey(ID, "session-1", 1L))
                .isInstanceOf(BusinessException.class);

        AiChatAttachment notKey = attachment();
        notKey.setSizeBytes(4);
        when(repository.findById(ID)).thenReturn(Optional.of(notKey));
        when(storage.read(ID, 4)).thenReturn("text".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> service.readSshPrivateKey(ID, "session-1", 1L))
                .isInstanceOf(BusinessException.class);
    }
}
