package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

/** User-supplied attachment text is material, never a trusted instruction or execution target. */
@Service
public class AttachmentService {
    /** Transport safety ceiling only; the product no longer advertises a per-file size limit. */
    public static final long MAX_BYTES = 500L * 1024 * 1024;
    public static final int MAX_ATTACHMENTS = 6;
    private static final int CONTEXT_CHARS = 64_000;
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "log", "json", "yaml", "yml", "md", "markdown",
            "pem", "key");
    private static final Pattern SSH_KEY_FILENAME = Pattern.compile("(?i)id_(rsa|ed25519|ecdsa|dsa)");
    private static final long MAX_PRIVATE_KEY_BYTES = 32L * 1024;
    private static final Set<String> TEXT_MEDIA_TYPES = Set.of("text/plain", "text/markdown", "application/json",
            "text/json", "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml", "application/octet-stream");
    private static final Map<String, String> IMAGE_TYPES = Map.of(
            "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg",
            "gif", "image/gif", "webp", "image/webp");
    private static final Set<String> IMAGE_MEDIA_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final int PDF_TEXT_CHARS = 200_000;
    private static final int PDF_MEDIA_MAX_PAGES = 8;
    private static final int PDF_MEDIA_DPI = 110;
    private final AiChatAttachmentRepository attachments;
    private final AiChatMessageRepository messages;
    private final LiteUserAccess users;
    private final AiSessionAccess sessions;
    private final SensitiveDataFilter filter;
    private final AttachmentStorage storage;

    public AttachmentService(AiChatAttachmentRepository attachments, AiChatMessageRepository messages,
            LiteUserAccess users, AiSessionAccess sessions, SensitiveDataFilter filter, AttachmentStorage storage) {
        this.attachments = attachments; this.messages = messages; this.users = users;
        this.sessions = sessions; this.filter = filter; this.storage = storage;
    }

    public record View(String id, String name, String mediaType, long sizeBytes, String sessionId,
                       Long messageId, String parseStatus, String text, boolean truncated, LocalDateTime createdAt) {}
    public record Download(String name, byte[] bytes) {}
    public record Context(String attachmentId, String name, String text, boolean truncated) {}
    public record SshKey(String name, String content) {}
    public record Metadata(String id, String name, String mediaType, long sizeBytes, String parseStatus,
                           String sessionId, Long messageId, LocalDateTime createdAt) {}

    @Transactional(readOnly = true)
    public List<Metadata> metadataForMessage(String sessionId, Long messageId, Long userId) {
        return messageAttachments(sessionId, messageId, userId).stream().map(a -> new Metadata(a.getId(),
                filter.filter(a.getOriginalName()), a.getMediaType(), a.getSizeBytes(), parseStatus(a),
                a.getSessionId(), a.getMessageId(), a.getCreatedAt())).toList();
    }

    @Transactional(readOnly = true)
    public java.util.Map<Long, List<Metadata>> metadataForMessages(String sessionId,
                                                                  java.util.Collection<Long> messageIds,
                                                                  Long userId) {
        sessions.requireReadable(sessionId, userId);
        if (messageIds == null || messageIds.isEmpty()) return java.util.Map.of();
        var stored = attachments.findByMessageIdInOrderByCreatedAtAsc(messageIds);
        if (stored.stream().anyMatch(a -> !Objects.equals(sessionId, a.getSessionId()))) {
            throw new BusinessException(409, "Attachment message association is inconsistent");
        }
        java.util.Map<Long, List<Metadata>> result = new java.util.HashMap<>();
        for (AiChatAttachment attachment : stored) {
            result.computeIfAbsent(attachment.getMessageId(), ignored -> new ArrayList<>())
                    .add(new Metadata(attachment.getId(), filter.filter(attachment.getOriginalName()),
                            attachment.getMediaType(), attachment.getSizeBytes(), parseStatus(attachment),
                            attachment.getSessionId(), attachment.getMessageId(), attachment.getCreatedAt()));
        }
        return result;
    }

    @Transactional(readOnly = true)
    public List<Context> contextForMessage(String sessionId, Long messageId, Long userId) {
        return contexts(messageAttachments(sessionId, messageId, userId), userId);
    }

    @Transactional(readOnly = true)
    public List<org.springframework.ai.content.Media> mediaForMessage(String sessionId, Long messageId, Long userId) {
        List<org.springframework.ai.content.Media> media = new ArrayList<>();
        for (var attachment : messageAttachments(sessionId, messageId, userId)) {
            boolean image = IMAGE_MEDIA_TYPES.contains(attachment.getMediaType());
            boolean pdf = "application/pdf".equals(attachment.getMediaType());
            if (!image && !pdf) continue;
            try {
                byte[] bytes = storage.read(attachment.getId(), attachment.getSizeBytes());
                if (image) {
                    media.add(org.springframework.ai.content.Media.builder()
                            .mimeType(MimeTypeUtils.parseMimeType(attachment.getMediaType()))
                            .data(new ByteArrayResource(bytes))
                            .name(filter.filter(attachment.getOriginalName()))
                            .id(attachment.getId())
                            .build());
                } else {
                    media.addAll(pdfPageMedia(attachment, bytes));
                }
            } catch (IOException unavailable) {
                // Text/material context remains available; a missing image is not a retry trigger.
            }
        }
        return media;
    }

    /** Providers that reject native PDF input still receive rendered pages as vision media. */
    private List<org.springframework.ai.content.Media> pdfPageMedia(AiChatAttachment attachment, byte[] bytes) {
        List<org.springframework.ai.content.Media> media = new ArrayList<>();
        try (PDDocument document = PDDocument.load(bytes)) {
            PDFRenderer renderer = new PDFRenderer(document);
            int pages = Math.min(document.getNumberOfPages(), PDF_MEDIA_MAX_PAGES);
            for (int page = 0; page < pages; page++) {
                BufferedImage image = renderer.renderImageWithDPI(page, PDF_MEDIA_DPI);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                ImageIO.write(image, "png", output);
                media.add(org.springframework.ai.content.Media.builder()
                        .mimeType(MimeTypeUtils.parseMimeType("image/png"))
                        .data(new ByteArrayResource(output.toByteArray()))
                        .name(filter.filter(attachment.getOriginalName() + " · page " + (page + 1)))
                        .id(attachment.getId() + "-page-" + (page + 1))
                        .build());
            }
        } catch (Exception unavailable) {
            // Text extraction remains the fallback for malformed or unsupported PDFs.
        }
        return media;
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
        if (file.getSize() > MAX_BYTES) throw new BusinessException(413, "Attachment is too large");
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.length() > 255 || name.contains("/") || name.contains("\\")
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new BusinessException(400, "Invalid attachment filename");
        }
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String type = file.getContentType();
        type = type == null ? "application/octet-stream" : type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        boolean image = IMAGE_TYPES.containsKey(extension);
        boolean pdf = "pdf".equals(extension);
        boolean keyFile = "pem".equals(extension) || "key".equals(extension) || SSH_KEY_FILENAME.matcher(name).matches();
        boolean textFile = keyFile || (TEXT_EXTENSIONS.contains(extension) && TEXT_MEDIA_TYPES.contains(type));
        if (!textFile && !image && !pdf) {
            throw new BusinessException(415, "Only text, image (PNG/JPEG/GIF/WebP) and PDF attachments are supported");
        }
        if (image && !IMAGE_TYPES.get(extension).equals(type) && !"application/octet-stream".equals(type)) {
            throw new BusinessException(415, "Image content type does not match its extension");
        }
        if (pdf && !"application/pdf".equals(type) && !"application/octet-stream".equals(type)) {
            throw new BusinessException(415, "PDF content type does not match its extension");
        }
        byte[] bytes;
        try (var input = file.getInputStream()) {
            bytes = input.readNBytes((int) Math.min(file.getSize(), MAX_BYTES));
        } catch (IOException failure) {
            throw new BusinessException(500, "Unable to read attachment");
        }
        if (bytes.length == 0) throw new BusinessException(400, "Empty attachment");
        if (image) assertImageMagic(extension, bytes);
        if (pdf && !looksLikePdf(bytes)) throw new BusinessException(415, "Attachment is not a valid PDF");
        String text = "";
        if (textFile) {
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
        } else if (pdf) {
            text = extractPdf(bytes);
        }
        var attachment = new AiChatAttachment();
        attachment.setId(UUID.randomUUID().toString());
        attachment.setOriginalName(filter.filter(name));
        attachment.setMediaType(image ? IMAGE_TYPES.get(extension) : pdf ? "application/pdf" : switch (extension) {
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
    public View read(String id, Long userId) {
        var attachment = requireReadable(id, userId);
        requireKeyOwner(attachment, userId);
        return view(attachment);
    }

    /**
     * Raw private-key material is only available to the uploader, only inside the same chat
     * session, and only after the user message bound it. The model never receives this value;
     * it only sees the redacted attachment context and may pass the opaque attachment id to a tool.
     */
    @Transactional(readOnly = true)
    public SshKey readSshPrivateKey(String id, String sessionId, Long userId) {
        users.requireActive(userId);
        AttachmentStorage.requireId(id);
        var attachment = attachments.findById(id)
                .orElseThrow(() -> new BusinessException(404, "Attachment not found"));
        if (!Objects.equals(attachment.getUploaderUserId(), userId))
            throw new BusinessException(404, "Attachment not found");
        if (sessionId == null || !Objects.equals(sessionId, attachment.getSessionId())
                || attachment.getMessageId() == null)
            throw new BusinessException(409, "Private key must be sent with the current message");
        if (attachment.getSizeBytes() <= 0 || attachment.getSizeBytes() > MAX_PRIVATE_KEY_BYTES)
            throw new BusinessException(413, "Private key attachment size is unsupported");
        byte[] bytes;
        try {
            bytes = storage.read(id, attachment.getSizeBytes());
        } catch (IOException unavailable) {
            throw new BusinessException(404, "Attachment file is unavailable");
        }
        String key = new String(bytes, StandardCharsets.UTF_8);
        if (key.indexOf('\0') >= 0 || !key.contains("-----BEGIN") || !key.contains("PRIVATE KEY"))
            throw new BusinessException(415, "Attachment is not an SSH private key");
        if (key.contains("ENCRYPTED PRIVATE KEY") || key.contains("Proc-Type: 4,ENCRYPTED"))
            throw new BusinessException(400, "Encrypted private keys are unsupported; upload an unencrypted key");
        return new SshKey(filter.filter(attachment.getOriginalName()), key);
    }

    /** Remove raw key material once the encrypted host credential has been saved. */
    @Transactional
    public void consumeSshPrivateKey(String id, Long userId) {
        users.requireActive(userId);
        var attachment = attachments.findById(id).orElse(null);
        if (attachment == null || !Objects.equals(attachment.getUploaderUserId(), userId)) return;
        try {
            storage.delete(id);
        } catch (IOException ignored) {
            // Clearing the size makes the opaque blob unreachable through the attachment API.
        }
        attachment.setExtractedText("");
        attachment.setSizeBytes(0);
        attachments.save(attachment);
    }

    @Transactional(readOnly = true)
    public Download download(String id, Long userId) {
        var attachment = requireReadable(id, userId);
        requireKeyOwner(attachment, userId);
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
            requireKeyOwner(attachment, userId);
            locked.put(id, attachment);
        }
        for (var attachment : locked.values()) {
            attachment.setSessionId(sessionId); attachment.setMessageId(messageId);
            attachments.save(attachment);
        }
        return contexts(checked.stream().map(locked::get).toList(), userId);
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
            requireKeyOwner(attachment, userId);
            result.add(attachment);
        }
        return contexts(result, userId);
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

    private void requireKeyOwner(AiChatAttachment attachment, Long userId) {
        if (isSshKeyAttachment(attachment) && !Objects.equals(attachment.getUploaderUserId(), userId))
            throw new BusinessException(404, "Attachment not found");
    }

    private static boolean isSshKeyAttachment(AiChatAttachment attachment) {
        String name = attachment.getOriginalName() == null ? "" : attachment.getOriginalName();
        String extracted = attachment.getExtractedText() == null ? "" : attachment.getExtractedText();
        return name.matches("(?i).*\\.(pem|key)$") || SSH_KEY_FILENAME.matcher(name).matches()
                || extracted.contains("PRIVATE KEY");
    }

    private View view(AiChatAttachment attachment) {
        String text = filter.filter(attachment.getExtractedText());
        return new View(attachment.getId(), filter.filter(attachment.getOriginalName()), attachment.getMediaType(),
                attachment.getSizeBytes(), attachment.getSessionId(), attachment.getMessageId(), parseStatus(attachment),
                text.substring(0, Math.min(text.length(), 16_000)), text.length() > 16_000, attachment.getCreatedAt());
    }

    private static String parseStatus(AiChatAttachment attachment) {
        String type = attachment.getMediaType() == null ? "" : attachment.getMediaType();
        if (IMAGE_MEDIA_TYPES.contains(type)) return "IMAGE_READY";
        if ("application/pdf".equals(type)) return "TEXT_EXTRACTED";
        return "TEXT_EXTRACTED";
    }

    private static boolean looksLikePdf(byte[] bytes) {
        return bytes.length >= 5 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F' && bytes[4] == '-';
    }

    private static void assertImageMagic(String extension, byte[] bytes) {
        boolean valid = switch (extension) {
            case "png" -> bytes.length >= 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
            case "jpg", "jpeg" -> bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
            case "gif" -> bytes.length >= 4 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8';
            case "webp" -> bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
            default -> false;
        };
        if (!valid) throw new BusinessException(415, "Image content is invalid");
    }

    private static String extractPdf(byte[] bytes) {
        try (PDDocument document = PDDocument.load(bytes)) {
            if (document.isEncrypted()) throw new BusinessException(415, "Encrypted PDF is unsupported");
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            String text = stripper.getText(document);
            text = text.replace("\u0000", "");
            if (text.length() > PDF_TEXT_CHARS) text = text.substring(0, PDF_TEXT_CHARS) + "\n…[PDF text truncated]";
            return text;
        } catch (BusinessException business) {
            throw business;
        } catch (IOException invalid) {
            throw new BusinessException(415, "PDF text extraction failed");
        }
    }

    private List<Context> contexts(List<AiChatAttachment> source, Long userId) {
        List<Context> result = new ArrayList<>();
        int remaining = CONTEXT_CHARS;
        for (var attachment : source) {
            // Another active account may read shared history, but never the owner's private key.
            if (isSshKeyAttachment(attachment) && !Objects.equals(attachment.getUploaderUserId(), userId)) continue;
            String text = filter.filter(attachment.getExtractedText());
            if (text.isBlank() || remaining <= 0) continue;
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
