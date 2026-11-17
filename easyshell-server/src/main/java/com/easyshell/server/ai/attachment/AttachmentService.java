package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.LocalDateTime;
import java.util.*;

/** User-supplied attachment text is material, never a trusted instruction or execution target. */
@Service
public class AttachmentService {
    public static final int HARD_MAX_BYTES = 10 * 1024 * 1024;
    public static final int MAX_ATTACHMENTS = 6;
    private static final int CONTEXT_CHARS = 64_000;
    private static final Set<String> EXTENSIONS = Set.of("txt", "log", "json", "yaml", "yml", "md", "markdown");
    private static final Set<String> MEDIA_TYPES = Set.of("text/plain", "text/markdown", "application/json",
            "text/json", "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml", "application/octet-stream");
    private final AiChatAttachmentRepository attachments;
    private final AiChatMessageRepository messages;
    private final LiteUserAccess users;
    private final AiSessionAccess sessions;
    private final SensitiveDataFilter filter;
    private final AttachmentStorage storage;
    private final long maxBytes;

    public AttachmentService(AiChatAttachmentRepository attachments, AiChatMessageRepository messages,
            LiteUserAccess users, AiSessionAccess sessions, SensitiveDataFilter filter, AttachmentStorage storage,
            @Value("${easyshell.ai.attachments.max-bytes:1048576}") long maxBytes) {
        if (maxBytes < 1 || maxBytes > HARD_MAX_BYTES) throw new IllegalArgumentException("Invalid attachment size limit");
        this.attachments = attachments; this.messages = messages; this.users = users;
        this.sessions = sessions; this.filter = filter; this.storage = storage; this.maxBytes = maxBytes;
    }

    public record View(String id, String name, String mediaType, long sizeBytes, String sessionId,
                       Long messageId, String parseStatus, String text, boolean truncated, LocalDateTime createdAt) {}
    public record Download(String name, byte[] bytes) {}
    public record Context(String attachmentId, String name, String text, boolean truncated) {}
    public record Metadata(String id, String name, String mediaType, long sizeBytes, String parseStatus,
                           String sessionId, Long messageId, LocalDateTime createdAt) {}

    @Transactional(readOnly = true)
    public List<Metadata> metadataForMessage(String sessionId, Long messageId, Long userId) {
        return messageAttachments(sessionId, messageId, userId).stream().map(a -> new Metadata(a.getId(),
                filter.filter(a.getOriginalName()), a.getMediaType(), a.getSizeBytes(), "TEXT_EXTRACTED",
                a.getSessionId(), a.getMessageId(), a.getCreatedAt())).toList();
    }

    @Transactional(readOnly = true)
    public List<Context> contextForMessage(String sessionId, Long messageId, Long userId) {
        return contexts(messageAttachments(sessionId, messageId, userId));
    }

    private List<AiChatAttachment> messageAttachments(String sessionId, Long messageId, Long userId) {
        sessions.requireReadable(sessionId, userId);
        if (messageId == null) return List.of();
        var stored = attachments.findByMessageIdOrderByCreatedAtAsc(messageId);
        if (stored.stream().anyMatch(a -> !Objects.equals(sessionId, a.getSessionId()))) {
            throw new BusinessException(409, "Attachment message association is inconsistent");
        }
        return stored;
    }

    @Transactional
    public View upload(MultipartFile file, String sessionId, Long userId) {
        users.requireActive(userId);
        if (sessionId != null) sessions.requireReadable(sessionId, userId);
        if (file == null || file.isEmpty()) throw new BusinessException(400, "Empty attachment");
        if (file.getSize() > maxBytes) throw new BusinessException(413, "Attachment is too large");
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 255 || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(400, "Invalid attachment filename");
        }
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = file.getContentType();
        type = type == null ? "application/octet-stream" : type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (!EXTENSIONS.contains(extension) || !MEDIA_TYPES.contains(type)) {
            throw new BusinessException(415, "Only UTF-8 text, log, JSON, YAML and Markdown attachments are supported");
        }
        byte[] bytes;
        try (var input = file.getInputStream()) {
            bytes = input.readNBytes((int) maxBytes + 1);
        } catch (IOException failure) {
            throw new BusinessException(500, "Unable to read attachment");
        }
        if (bytes.length > maxBytes) throw new BusinessException(413, "Attachment is too large");
        if (bytes.length == 0) throw new BusinessException(400, "Empty attachment");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) {
            throw new BusinessException(415, "Attachment must be UTF-8 text");
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        if (text.codePoints().anyMatch(ch -> Character.isISOControl(ch) && ch != '\n' && ch != '\r' && ch != '\t')) {
            throw new BusinessException(415, "Binary attachment content is unsupported");
        }
        var attachment = new AiChatAttachment();
        attachment.setId(UUID.randomUUID().toString());
        attachment.setOriginalName(filter.filter(name));
        attachment.setMediaType(switch (extension) {
            case "json" -> "application/json";
            case "md", "markdown" -> "text/markdown";
            case "yaml", "yml" -> "application/yaml";
            default -> "text/plain";
        });
        attachment.setSizeBytes(bytes.length); attachment.setUploaderUserId(userId);
        attachment.setSessionId(sessionId); attachment.setExtractedText(filter.filter(text));
        attachment.setCreatedAt(LocalDateTime.now());
        try {
            storage.write(attachment.getId(), bytes);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) cleanup(attachment.getId());
                    }
                });
            }
            attachments.saveAndFlush(attachment);
        } catch (IOException failure) {
            cleanup(attachment.getId());
            throw new BusinessException(500, "Unable to store attachment");
        } catch (RuntimeException failure) {
            cleanup(attachment.getId());
            throw failure;
        }
        return view(attachment);
    }

    @Transactional(readOnly = true)
    public View read(String id, Long userId) { return view(requireReadable(id, userId)); }

    @Transactional(readOnly = true)
    public Download download(String id, Long userId) {
        var attachment = requireReadable(id, userId);
        try { return new Download(attachment.getOriginalName(), storage.read(id, attachment.getSizeBytes())); }
        catch (IOException failure) { throw new BusinessException(404, "Attachment file is unavailable"); }
    }

    /** Call after persisting the user message, in the same transaction. Returns filtered model context.
     * Attachments may only bind once; a retry against the same message is idempotent. */
    @Transactional
    public List<Context> bindToMessage(List<String> ids, String sessionId, Long messageId, Long userId) {
        users.requireActive(userId);
        List<String> checked = checkedIds(ids);
        if (checked.isEmpty()) return List.of();
        sessions.requireReadable(sessionId, userId);
        var message = messages.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Message not found"));
        if (!Objects.equals(sessionId, message.getSessionId()) || !"user".equals(message.getRole())) {
            throw new BusinessException(409, "Attachment requires a user message in the target session");
        }
        Map<String, AiChatAttachment> locked = new HashMap<>();
        // Deterministic locking order avoids deadlocks for overlapping attachment batches.
        for (String id : checked.stream().sorted().toList()) {
            var attachment = attachments.findForUpdate(id)
                    .orElseThrow(() -> new BusinessException(404, "Attachment not found"));
            checkSession(attachment, userId);
            if ((attachment.getSessionId() != null && !sessionId.equals(attachment.getSessionId()))
                    || (attachment.getMessageId() != null && !messageId.equals(attachment.getMessageId()))) {
                throw new BusinessException(409, "Attachment is already associated with another message or session");
            }
            locked.put(id, attachment);
        }
        for (var attachment : locked.values()) {
            attachment.setSessionId(sessionId); attachment.setMessageId(messageId);
            attachments.save(attachment);
        }
        return contexts(checked.stream().map(locked::get).toList());
    }

    /** Preflight before invoking a model. Call bindToMessage to persist associations on acceptance. */
    @Transactional(readOnly = true)
    public List<Context> resolveForChat(List<String> ids, String sessionId, Long userId) {
        users.requireActive(userId);
        if (sessionId != null) sessions.requireReadable(sessionId, userId);
        List<AiChatAttachment> result = new ArrayList<>();
        for (String id : checkedIds(ids)) {
            var attachment = requireReadable(id, userId);
            if ((attachment.getSessionId() != null && !attachment.getSessionId().equals(sessionId))
                    || attachment.getMessageId() != null) {
                throw new BusinessException(409, "Attachment cannot be associated with this message");
            }
            result.add(attachment);
        }
        return contexts(result);
    }

    private List<String> checkedIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > MAX_ATTACHMENTS || new HashSet<>(ids).size() != ids.size()) {
            throw new BusinessException(400, "Use at most six distinct attachments");
        }
        ids.forEach(AttachmentStorage::requireId);
        return List.copyOf(ids);
    }

    private AiChatAttachment requireReadable(String id, Long userId) {
        users.requireActive(userId); AttachmentStorage.requireId(id);
        var attachment = attachments.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Attachment not found"));
        checkSession(attachment, userId);
        return attachment;
    }

    private void checkSession(AiChatAttachment attachment, Long userId) {
        if (attachment.getSessionId() != null) sessions.requireReadable(attachment.getSessionId(), userId);
    }

    private View view(AiChatAttachment attachment) {
        String text = filter.filter(attachment.getExtractedText());
        return new View(attachment.getId(), filter.filter(attachment.getOriginalName()), attachment.getMediaType(),
                attachment.getSizeBytes(), attachment.getSessionId(), attachment.getMessageId(), "TEXT_EXTRACTED",
                text.substring(0, Math.min(text.length(), 16_000)), text.length() > 16_000, attachment.getCreatedAt());
    }

    private List<Context> contexts(List<AiChatAttachment> source) {
        List<Context> result = new ArrayList<>();
        int remaining = CONTEXT_CHARS;
        for (var attachment : source) {
            String text = filter.filter(attachment.getExtractedText());
            int length = Math.min(text.length(), remaining);
            result.add(new Context(attachment.getId(), filter.filter(attachment.getOriginalName()),
                    text.substring(0, length), length < text.length()));
            remaining -= length;
        }
        return List.copyOf(result);
    }

    private void cleanup(String id) {
        try { storage.delete(id); }
        catch (IOException failure) { /* An unreferenced opaque blob cannot be read through the API. */ }
    }
}
