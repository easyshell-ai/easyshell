package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.AttachmentInputs.Kind;
import com.easyshell.server.ai.attachment.AttachmentInputs.Part;
import com.easyshell.server.ai.attachment.AttachmentInputs.Version;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository;
import com.easyshell.server.ai.model.entity.AiChatSession;
import com.easyshell.server.ai.repository.AiChatMessageRepository;
import com.easyshell.server.ai.security.AiSessionAccess;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.security.LiteUserAccess;
import jakarta.annotation.PreDestroy;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.ai.content.Media;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.util.MimeTypeUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** User-supplied attachment text is material, never a trusted instruction or execution target. */
@Service
public class AttachmentService {
    /** Default transport ceiling when no deployment override exists. */
    public static final long MAX_BYTES = 20L * 1024 * 1024;
    public static final int MAX_ATTACHMENTS = 6;
    private static final String REUSE = "reuse:";
    private static final int CONTEXT_CHARS = 64_000;
    private static final int HISTORY_BATCH = 128;
    private static final Set<String> TEXT_EXTENSIONS = Set.of("txt", "log", "json", "yaml", "yml", "md", "markdown",
            "pem", "key");
    private static final Pattern SSH_KEY_FILENAME = Pattern.compile("(?i)id_(rsa|ed25519|ecdsa|dsa)");
    private static final long MAX_PRIVATE_KEY_BYTES = 32L * 1024;
    static final Set<String> TEXT_MEDIA_TYPES = Set.of("text/plain", "text/markdown", "application/json",
            "text/json", "application/yaml", "application/x-yaml", "text/yaml", "text/x-yaml", "application/octet-stream");
    private static final Map<String, String> IMAGE_TYPES = Map.of(
            "png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg",
            "gif", "image/gif", "webp", "image/webp");
    static final Set<String> IMAGE_MEDIA_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final int PDF_TEXT_CHARS = 200_000;
    private static final int PDF_RENDER_MAX_DPI = 110;
    private static final int PDF_RENDER_MIN_DPI = 36;
    /** The worker enforces the deadline itself; this only bounds a wedged parent-side task. */
    private static final long WORKER_EXIT_GRACE_MS = 10_000L;
    private final AiChatAttachmentRepository attachments;
    private final AiChatMessageRepository messages;
    private final LiteUserAccess users;
    private final AiSessionAccess sessions;
    private final SensitiveDataFilter filter;
    private final AttachmentStorage storage;
    private final AttachmentParseProcess parseProcess;
    private final TransactionTemplate transactions;
    private final EntityManager entityManager;

    @Value("${easyshell.ai.attachments.max-bytes:20971520}")
    private long maxAttachmentBytes = MAX_BYTES;
    @Value("${easyshell.ai.attachments.parse-max-bytes:20971520}")
    private long parseMaxBytes = 20L * 1024 * 1024;
    @Value("${easyshell.ai.attachments.text-max-bytes:2097152}")
    private long textMaxBytes = 2L * 1024 * 1024;
    @Value("${easyshell.ai.attachments.media-max-bytes:20971520}")
    private long mediaMaxBytes = 20L * 1024 * 1024;
    @Value("${easyshell.ai.attachments.pdf-max-pages:50}")
    private int pdfMaxPages = 50;
    @Value("${easyshell.ai.attachments.pdf-render-max-pages:8}")
    private int pdfRenderMaxPages = 8;
    @Value("${easyshell.ai.attachments.pdf-render-max-page-pixels:4000000}")
    private long pdfRenderMaxPagePixels = 4_000_000L;
    @Value("${easyshell.ai.attachments.pdf-render-max-total-pixels:16000000}")
    private long pdfRenderMaxTotalPixels = 16_000_000L;
    @Value("${easyshell.ai.attachments.parse-concurrency:2}")
    private int parseConcurrency = 2;
    @Value("${easyshell.ai.attachments.parse-timeout-ms:30000}")
    private long parseTimeoutMs = 30_000L;

    private volatile ExecutorService parseExecutor;
    private volatile Semaphore parseSemaphore;

    public AttachmentService(AiChatAttachmentRepository attachments, AiChatMessageRepository messages,
            LiteUserAccess users, AiSessionAccess sessions, SensitiveDataFilter filter, AttachmentStorage storage,
            AttachmentParseProcess parseProcess, TransactionTemplate transactions, EntityManager entityManager) {
        this.attachments = attachments; this.messages = messages; this.users = users;
        this.sessions = sessions; this.filter = filter; this.storage = storage;
        this.parseProcess = parseProcess;
        this.transactions = transactions;
        this.entityManager = entityManager;
    }

    public record View(String id, String name, String mediaType, long sizeBytes, String sessionId,
                       Long messageId, String parseStatus, String text, boolean truncated, LocalDateTime createdAt,
                       String extractionCoverage, Integer textPages, Integer totalPages) {}
    public record Download(String name, long sizeBytes, InputStream stream) {}
    public record Context(String attachmentId, String name, String text, boolean truncated,
                          String parseStatus, String extractionCoverage, Integer textPages, Integer totalPages) {
        public Context(String attachmentId, String name, String text, boolean truncated) {
            this(attachmentId, name, text, truncated, "UNAVAILABLE", "UNKNOWN", null, null);
        }
    }
    public record MessageInputs(List<Context> materials, List<Media> media) {}
    public record SshKey(String name, String content) {}
    public record Metadata(String id, String name, String mediaType, long sizeBytes, String parseStatus,
                           String sessionId, Long messageId, LocalDateTime createdAt,
                           String extractionCoverage, Integer textPages, Integer totalPages) {}

    record SessionFile(String versionId, Long messageId, String name, String mediaType, long sizeBytes,
                       String parseStatus, String text, List<Integer> renderedPages, int pdfTextPageLimit,
                       AttachmentExtraction extraction, Version version) {}

    /** A single metadata-only read per batch, even for repeated pages and overlapping reads. */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public void requireCurrent(String session, Long actor, Set<Version> versions) {
        var sources = new HashSet<String>();
        sources.add(session);
        var expected = new HashMap<String, Version>();
        for (var version : versions) {
            sources.add(version.session());
            if (expected.put(version.id(), version) != null) throw AttachmentInputs.unavailable();
        }
        for (var source : sources) {
            if (!source.equals(sessions.requireReadable(source, actor).getId())) throw AttachmentInputs.unavailable();
        }
        var ids = List.copyOf(expected.keySet());
        for (int i = 0; i < ids.size(); i += 512) {
            for (var row : attachments.activeBindings(session, ids.subList(i, Math.min(i + 512, ids.size())))) {
                var version = expected.remove(row.getId());
                if (version == null || !version.matches(row)) throw AttachmentInputs.unavailable();
            }
        }
        if (!expected.isEmpty()) throw AttachmentInputs.unavailable();
        try {
            for (var version : versions) {
                String blob = version.source() == null ? version.id() : version.source();
                if (!version.stamp().equals(storage.stamp(blob, version.stamp().size()))) throw AttachmentInputs.unavailable();
            }
        } catch (IOException unavailable) {
            throw AttachmentInputs.unavailable();
        }
    }

    /** The caller supplies local user message IDs from the active context, never model arguments. */
    List<SessionFile> sessionFiles(String sessionId, Long userId, Collection<Long> activeIds, String versionId) {
        if (!sessionId.equals(sessions.requireReadable(sessionId, userId).getId()) || activeIds.isEmpty()) {
            return List.of();
        }
        var candidates = versionId == null ? attachments.findByMessageIdInOrderByCreatedAtAsc(activeIds)
                : attachments.findById(versionId).stream().toList();
        List<SessionFile> files = new ArrayList<>();
        for (var file : candidates) {
            if (!sessionId.equals(file.getSessionId()) || !userId.equals(file.getUploaderUserId())
                    || file.getMessageId() == null || !activeIds.contains(file.getMessageId())
                    || versionId != null && !versionId.equals(file.getId())
                    || file.getSizeBytes() <= 0 || isSshKeyAttachment(file)) continue;
            if (file.getSourceId() != null && attachments.findById(file.getSourceId())
                    .filter(source -> file.getSourceId().equals(source.getId()) && isLibraryOriginal(source, userId)
                            && source.getSizeBytes() == file.getSizeBytes() && source.getMediaType().equals(file.getMediaType()))
                    .isEmpty()) continue;
            try {
                var result = sessionFile(file, versionId != null);
                if (result != null) files.add(result);
            } catch (IOException unavailable) {
                // A deleted or replaced blob is no longer a readable version.
            }
        }
        files.sort(Comparator.comparing(SessionFile::messageId).thenComparing(SessionFile::versionId));
        return files;
    }

    private SessionFile sessionFile(AiChatAttachment file, boolean read) throws IOException {
        var version = Version.capture(file, storage);
        String status;
        String text = "";
        List<Integer> pages = List.of();
        boolean pdf = "application/pdf".equals(file.getMediaType());
        boolean image = IMAGE_MEDIA_TYPES.contains(file.getMediaType());
        if (!pdf && !image && !TEXT_MEDIA_TYPES.contains(file.getMediaType())) return null;
        long limit = pdf ? parseMaxBytes : Math.min(textMaxBytes, MAX_BYTES);
        AttachmentExtraction extraction = AttachmentExtraction.UNKNOWN;
        if (image) {
            status = "IMAGE_ONLY";
            extraction = AttachmentExtraction.IMAGE;
        } else if (file.getSizeBytes() > Math.max(1, limit)) {
            status = "SIZE_LIMIT";
            extraction = AttachmentExtraction.SIZE_LIMIT;
        } else if (pdf) {
            // Listing does not run a worker. A read always reports a fresh result for this blob.
            status = "PDF_UNVERIFIED";
            if (!read) {
                extraction = AttachmentExtraction.stored(file);
            } else {
                var parsed = parsePdf(file.storageId(), file.getSizeBytes());
                status = parsed.status().name();
                if (parsed.status() == AttachmentParseProcess.Status.TIMEOUT) extraction = AttachmentExtraction.TIMEOUT;
                if (parsed.status() == AttachmentParseProcess.Status.OK) {
                    if (containsPrivateKey(parsed.text())) return null;
                    extraction = AttachmentExtraction.pdf(parsed);
                    if (extraction.hasText()) text = filter.filter(parsed.text());
                    status = extraction.status().name();
                    if (file.getSizeBytes() <= Math.max(1, mediaMaxBytes)) {
                        pages = pdfPages(file).stream().map(AttachmentParseProcess.Page::number).toList();
                    }
                }
            }
        } else {
            // Upload limits can change. Read the actual blob under today's budget.
            try {
                String decoded = decodeText(storage.read(file.storageId(), file.getSizeBytes()));
                if (containsPrivateKey(decoded)) return null;
                extraction = AttachmentExtraction.plain(decoded);
                if (extraction.hasText()) text = filter.filter(decoded);
                status = extraction.status().name();
            } catch (BusinessException invalid) {
                if (invalid.getCode() != 415) throw invalid;
                status = "INVALID_TEXT";
            }
        }
        return new SessionFile(file.getId(), file.getMessageId(), filter.filter(file.getOriginalName()),
                file.getMediaType(), file.getSizeBytes(), status, text, pages, pdf ? Math.max(1, pdfMaxPages) : 0,
                extraction, version);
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
            var extraction = AttachmentExtraction.stored(attachment);
            result.computeIfAbsent(attachment.getMessageId(), ignored -> new ArrayList<>())
                    .add(new Metadata(attachment.getId(), filter.filter(attachment.getOriginalName()),
                            attachment.getMediaType(), attachment.getSizeBytes(), extraction.status().name(),
                            attachment.getSessionId(), attachment.getMessageId(), attachment.getCreatedAt(),
                            extraction.coverage().name(), extraction.textPages(), extraction.totalPages()));
        }
        return result;
    }

    /** Read one authorized history source. Keep text budgets and provenance local to each message. */
    public Map<Long, MessageInputs> inputsForMessages(String sessionId, Collection<Long> messageIds, Long userId) {
        var source = sessions.requireReadable(sessionId, userId);
        if (source == null || sessionId == null || !sessionId.equals(source.getId())) throw AttachmentInputs.unavailable();
        var ids = messageIds.stream().filter(Objects::nonNull).distinct().toList();
        var result = new HashMap<Long, MessageInputs>();
        for (int start = 0; start < ids.size(); start += HISTORY_BATCH) {
            var batch = ids.subList(start, Math.min(start + HISTORY_BATCH, ids.size()));
            var grouped = new LinkedHashMap<Long, List<AiChatAttachment>>();
            for (Long id : batch) grouped.put(id, new ArrayList<>());
            for (var file : attachments.findByMessageIdInOrderByCreatedAtAsc(batch)) {
                var files = grouped.get(file.getMessageId());
                if (files == null || !sessionId.equals(file.getSessionId())) {
                    throw new BusinessException(409, "Attachment message association is inconsistent");
                }
                files.add(file);
            }
            grouped.forEach((id, files) -> {
                if (!files.isEmpty()) result.put(id, new MessageInputs(materials(files, userId), media(files, userId)));
            });
        }
        return result;
    }

    @Transactional(readOnly = true)
    public List<Context> contextForMessage(String sessionId, Long messageId, Long userId) {
        return materials(messageAttachments(sessionId, messageId, userId), userId);
    }

    private List<Context> materials(List<AiChatAttachment> files, Long userId) {
        var materials = contexts(files, userId);
        if (materials.isEmpty()) return materials;
        var versions = new ArrayList<Version>();
        var parts = new ArrayList<Part>();
        try {
            for (var file : files) {
                if (parts.size() == materials.size()) break;
                var material = materials.get(parts.size());
                if (!file.getId().equals(material.attachmentId())) continue;
                var version = Version.capture(file, storage);
                versions.add(version);
                parts.add(version.part(Kind.TEXT, null, material.text().getBytes(StandardCharsets.UTF_8)));
            }
        } catch (IOException unavailable) {
            throw AttachmentInputs.unavailable();
        }
        return new AttachmentInputs<>(materials, userId, versions, parts);
    }

    @Transactional(readOnly = true)
    public List<Media> mediaForMessage(String sessionId, Long messageId, Long userId) {
        return media(messageAttachments(sessionId, messageId, userId), userId);
    }

    private List<Media> media(List<AiChatAttachment> files, Long userId) {
        List<Media> media = new ArrayList<>();
        var versions = new ArrayList<Version>();
        var parts = new ArrayList<Part>();
        for (var attachment : files) {
            boolean image = IMAGE_MEDIA_TYPES.contains(attachment.getMediaType());
            boolean pdf = "application/pdf".equals(attachment.getMediaType());
            if (!image && !pdf) continue;
            // Oversized media is not loaded into heap or sent to the model; text context remains.
            if (attachment.getSizeBytes() <= 0 || attachment.getSizeBytes() > Math.max(1, mediaMaxBytes)) continue;
            try {
                var version = Version.capture(attachment, storage);
                int before = media.size();
                if (image) {
                    byte[] bytes = storage.read(attachment.storageId(), attachment.getSizeBytes());
                    media.add(Media.builder()
                            .mimeType(MimeTypeUtils.parseMimeType(attachment.getMediaType()))
                            .data(new ByteArrayResource(bytes))
                            .name(filter.filter(attachment.getOriginalName()))
                            .id(attachment.getId())
                            .build());
                    parts.add(version.part(Kind.IMAGE, null, bytes));
                } else {
                    for (var page : pdfPages(attachment)) {
                        media.add(Media.builder()
                                .mimeType(MimeTypeUtils.IMAGE_PNG)
                                .data(new ByteArrayResource(page.png()))
                                .name(filter.filter(attachment.getOriginalName() + " · page " + page.number()))
                                .id(attachment.getId() + "-page-" + page.number())
                                .build());
                        parts.add(version.part(Kind.PDF_PAGE, page.number(), page.png()));
                    }
                }
                if (media.size() > before) versions.add(version);
            } catch (IOException unavailable) {
                // Text/material context remains available; a missing image is not a retry trigger.
            }
        }
        return new AttachmentInputs<>(media, userId, versions, parts);
    }

    private List<AttachmentParseProcess.Page> pdfPages(AiChatAttachment attachment) {
        Semaphore permits = parsePermits();
        if (!tryAcquire(permits)) return List.of();
        Future<List<AttachmentParseProcess.Page>> future;
        try {
            future = parseExecutor().submit(() -> {
                try {
                    return renderPdfPages(attachment);
                } finally {
                    // AttachmentParseProcess returns only after the worker has exited;
                    // release the permit here, never from the caller's timeout path.
                    permits.release();
                }
            });
        } catch (RejectedExecutionException busy) {
            permits.release();
            return List.of();
        }
        try {
            return future.get(parseTimeoutMillis() + WORKER_EXIT_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            future.cancel(true);
            return List.of();
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return List.of();
        } catch (ExecutionException unavailable) {
            return List.of();
        }
    }

    private List<AttachmentParseProcess.Page> renderPdfPages(AiChatAttachment attachment) {
        try (InputStream input = storage.open(attachment.storageId(), attachment.getSizeBytes())) {
            AttachmentParseProcess.Render rendered = parseProcess.render(input, Math.max(1, mediaMaxBytes),
                    Math.max(0, pdfRenderMaxPages), Math.max(1, pdfRenderMaxPagePixels),
                    Math.max(1, pdfRenderMaxTotalPixels), PDF_RENDER_MAX_DPI, PDF_RENDER_MIN_DPI,
                    parseTimeoutMillis());
            if (rendered.status() != AttachmentParseProcess.Status.OK) return List.of();
            return rendered.pages();
        } catch (IOException unavailable) {
            // Text extraction remains the fallback for malformed or unsupported PDFs.
            return List.of();
        }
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

    public View upload(MultipartFile file, String sessionId, Long userId) {
        users.requireActive(userId);
        if (sessionId != null) sessions.requireReadable(sessionId, userId);
        if (file == null || file.isEmpty()) throw new BusinessException(400, "Empty attachment");
        long limit = Math.max(1, maxAttachmentBytes);
        if (file.getSize() > limit) throw new BusinessException(413, "Attachment is too large");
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

        String id = UUID.randomUUID().toString();
        long size;
        try (InputStream input = file.getInputStream()) {
            // Stream straight to disk; the whole attachment never exists in a heap byte[].
            size = storage.writeFrom(id, input, limit);
        } catch (BusinessException failure) {
            cleanup(id);
            throw failure;
        } catch (IOException failure) {
            cleanup(id);
            throw new BusinessException(500, "Unable to read attachment");
        }

        var attachment = new AiChatAttachment();
        attachment.setId(id);
        try {
            if (size == 0) throw new BusinessException(400, "Empty attachment");
            byte[] prefix = storage.readPrefix(id, 16);
            if (image) assertImageMagic(extension, prefix);
            if (pdf && !looksLikePdf(prefix)) throw new BusinessException(415, "Attachment is not a valid PDF");

            attachment.setOriginalName(filter.filter(name));
            attachment.setMediaType(image ? IMAGE_TYPES.get(extension) : pdf ? "application/pdf" : switch (extension) {
                case "json" -> "application/json";
                case "md", "markdown" -> "text/markdown";
                case "yaml", "yml" -> "application/yaml";
                default -> "text/plain";
            });
            attachment.setSizeBytes(size); attachment.setUploaderUserId(userId);
            attachment.setSessionId(sessionId);
            long materialLimit = image ? mediaMaxBytes : pdf ? parseMaxBytes : textMaxBytes;
            if (size > Math.max(1, materialLimit)) {
                AttachmentExtraction.SIZE_LIMIT.store(attachment, "");
            } else if (image) {
                AttachmentExtraction.IMAGE.store(attachment, "");
            } else if (pdf) {
                extractPdf(attachment);
            } else {
                String text = decodeText(storage.read(id, size));
                AttachmentExtraction.plain(text).store(attachment, filter.filter(text));
            }
            attachment.setCreatedAt(LocalDateTime.now());
            // File IO and text extraction happen before this short persistence transaction.
            transactions.executeWithoutResult(status -> {
                if (sessionId != null) lockSession(sessionId);
                attachments.saveAndFlush(attachment);
            });
        } catch (BusinessException failure) {
            cleanup(id);
            throw failure;
        } catch (IOException failure) {
            cleanup(id);
            throw new BusinessException(500, "Unable to store attachment");
        } catch (RuntimeException failure) {
            cleanup(id);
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
        if (attachment.getSourceId() != null || !Objects.equals(attachment.getUploaderUserId(), userId))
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
        AttachmentExtraction.UNKNOWN.store(attachment, "");
        attachment.setSizeBytes(0);
        attachments.save(attachment);
    }

    @Transactional(readOnly = true)
    public Download download(String id, Long userId) {
        var attachment = requireReadable(id, userId);
        requireKeyOwner(attachment, userId);
        try {
            return new Download(attachment.getOriginalName(), attachment.getSizeBytes(),
                    storage.open(attachment.storageId(), attachment.getSizeBytes()));
        } catch (IOException failure) {
            throw new BusinessException(404, "Attachment file is unavailable");
        }
    }

    private void lockSession(String sessionId) {
        if (entityManager.find(AiChatSession.class, sessionId, LockModeType.PESSIMISTIC_WRITE) == null) {
            throw new BusinessException(404, "Session not found");
        }
    }

    /** The writer holds the session lock. Lock originals in binding order before changing any aliases. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void releaseSessionLocked(String sessionId) {
        attachments.originalIdsForSession(sessionId).stream().sorted().forEach(attachments::lockId);
        attachments.detachOriginals(sessionId);
        attachments.deleteAliases(sessionId);
    }

    /** Call after persisting the user message, in the same transaction. Returns filtered model context.
     * Attachments may only bind once; a retry against the same message is idempotent. */
    @Transactional
    public List<Context> bindToMessage(List<String> ids, String sessionId, Long messageId, Long userId) {
        users.requireActive(userId);
        List<String> checked = checkedIds(ids);
        if (checked.isEmpty()) return List.of();
        lockSession(sessionId);
        sessions.requireReadable(sessionId, userId);
        var message = messages.findById(messageId)
                .orElseThrow(() -> new BusinessException(404, "Message not found"));
        if (!Objects.equals(sessionId, message.getSessionId()) || !"user".equals(message.getRole())) {
            throw new BusinessException(409, "Attachment requires a user message in the target session");
        }
        Map<String, AiChatAttachment> locked = new LinkedHashMap<>();
        // Deterministic locking order avoids deadlocks for overlapping attachment batches.
        for (String id : checked.stream().sorted(Comparator.comparing(AttachmentService::originalId)).toList()) {
            var attachment = attachments.findForUpdate(originalId(id))
                    .orElseThrow(() -> new BusinessException(404, "Attachment not found"));
            // Preflight may have loaded this entity before a competing binding acquired the row lock.
            entityManager.refresh(attachment, LockModeType.PESSIMISTIC_WRITE);
            requireBindable(attachment, id, sessionId, messageId, userId);
            locked.put(id, attachment);
        }
        for (var entry : locked.entrySet()) {
            String id = entry.getKey();
            var attachment = entry.getValue();
            if (id.startsWith(REUSE)) {
                var binding = attachments.findBySourceIdAndMessageId(attachment.getId(), messageId)
                        .orElseGet(() -> reuse(attachment, sessionId, messageId));
                if (!sessionId.equals(binding.getSessionId()) || !userId.equals(binding.getUploaderUserId())) {
                    throw new BusinessException(409, "Inconsistent attachment binding");
                }
                entry.setValue(binding);
            } else {
                attachment.setSessionId(sessionId);
                attachment.setMessageId(messageId);
            }
            attachments.save(entry.getValue());
        }
        return contexts(checked.stream().map(locked::get).toList(), userId);
    }

    /** Preflight before invoking a model. Call bindToMessage to persist associations on acceptance. */
    @Transactional(readOnly = true)
    public List<Context> resolveForChat(List<String> ids, String sessionId, Long userId) {
        users.requireActive(userId);
        if (sessionId != null) sessions.requireReadable(sessionId, userId);
        var checked = checkedIds(ids);
        if (checked.isEmpty()) return List.of();
        var originals = new HashMap<String, AiChatAttachment>();
        for (var attachment : attachments.findAllById(checked.stream().map(AttachmentService::originalId).toList())) {
            originals.put(attachment.getId(), attachment);
        }
        List<AiChatAttachment> result = new ArrayList<>();
        for (String id : checked) {
            var attachment = originals.get(originalId(id));
            if (attachment == null) throw new BusinessException(404, "Attachment not found");
            requireBindable(attachment, id, sessionId, null, userId);
            result.add(attachment);
        }
        return contexts(result, userId);
    }

    private List<String> checkedIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        if (ids.size() > MAX_ATTACHMENTS || ids.stream().map(AttachmentService::originalId).distinct().count() != ids.size()) {
            throw new BusinessException(400, "Use at most six distinct attachments");
        }
        return List.copyOf(ids);
    }

    private static String originalId(String id) {
        String original = id != null && id.startsWith(REUSE) ? id.substring(REUSE.length()) : id;
        AttachmentStorage.requireId(original);
        return original;
    }

    private void requireBindable(AiChatAttachment source, String id, String sessionId, Long messageId, Long userId) {
        // Shared history grants read access, not permission to submit another user's upload.
        if (source.getSourceId() != null || !userId.equals(source.getUploaderUserId())) {
            throw new BusinessException(404, "Attachment not found");
        }
        checkSession(source, userId);
        if (!id.startsWith(REUSE)) {
            if ((source.getSessionId() != null && !source.getSessionId().equals(sessionId))
                    || (source.getMessageId() != null && !source.getMessageId().equals(messageId))) {
                throw new BusinessException(409, "Attachment cannot be associated with this message");
            }
            return;
        }
        if (!isLibraryOriginal(source, userId)) throw new BusinessException(404, "Attachment not found");
        try (var ignored = storage.open(source.getId(), source.getSizeBytes())) {
            // Revalidate the immutable blob before accepting a new reference to it.
        } catch (IOException missing) {
            throw new BusinessException(404, "Attachment file is unavailable");
        }
    }

    static boolean isLibraryOriginal(AiChatAttachment source, Long userId) {
        return source.getSourceId() == null && userId.equals(source.getUploaderUserId())
                && source.getSizeBytes() > 0 && !isSshKeyAttachment(source);
    }

    private static AiChatAttachment reuse(AiChatAttachment source, String sessionId, Long messageId) {
        var copy = new AiChatAttachment();
        copy.setId(UUID.randomUUID().toString());
        copy.setSourceId(source.getId());
        copy.setSessionId(sessionId);
        copy.setMessageId(messageId);
        copy.setUploaderUserId(source.getUploaderUserId());
        copy.setOriginalName(source.getOriginalName());
        copy.setMediaType(source.getMediaType());
        copy.setSizeBytes(source.getSizeBytes());
        AttachmentExtraction.stored(source).store(copy, source.getExtractedText());
        copy.setCreatedAt(LocalDateTime.now());
        return copy;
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
        return name.matches("(?i).*\\.(pem|key)$") || SSH_KEY_FILENAME.matcher(name).matches()
                || containsPrivateKey(attachment.getExtractedText());
    }

    private static boolean containsPrivateKey(String text) {
        return text != null && text.contains("PRIVATE KEY");
    }

    private static String decodeText(byte[] bytes) {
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
        return text;
    }

    private View view(AiChatAttachment attachment) {
        var extraction = AttachmentExtraction.stored(attachment);
        String text = extraction.hasText() ? filter.filter(attachment.getExtractedText()) : "";
        int length = prefixLength(text, 16_000);
        return new View(attachment.getId(), filter.filter(attachment.getOriginalName()), attachment.getMediaType(),
                attachment.getSizeBytes(), attachment.getSessionId(), attachment.getMessageId(), extraction.status().name(),
                text.substring(0, length), length < text.length(), attachment.getCreatedAt(),
                extraction.coverage().name(), extraction.textPages(), extraction.totalPages());
    }

    private static int prefixLength(String text, int limit) {
        int length = Math.min(text.length(), limit);
        return length > 0 && Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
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

    private void extractPdf(AiChatAttachment attachment) {
        var parsed = parsePdf(attachment.getId(), attachment.getSizeBytes());
        switch (parsed.status()) {
            case OK -> AttachmentExtraction.pdf(parsed).store(attachment, filter.filter(parsed.text()));
            case TIMEOUT -> AttachmentExtraction.TIMEOUT.store(attachment, "");
            case ENCRYPTED -> throw new BusinessException(415, "Encrypted PDF is unsupported");
            default -> throw new BusinessException(415, "PDF text extraction failed");
        }
    }

    private AttachmentParseProcess.Text parsePdf(String id, long size) {
        Semaphore permits = parsePermits();
        if (!tryAcquire(permits)) throw BusinessException.coded(503, "ATTACHMENT_PARSE_BUSY");
        Future<AttachmentParseProcess.Text> future;
        try {
            future = parseExecutor().submit(() -> {
                try {
                    return extractPdfText(id, size);
                } finally {
                    // AttachmentParseProcess kills and reaps the worker before returning,
                    // so this permit is released only after the child process exited.
                    permits.release();
                }
            });
        } catch (RejectedExecutionException busy) {
            permits.release();
            throw BusinessException.coded(503, "ATTACHMENT_PARSE_BUSY");
        }
        try {
            return future.get(parseTimeoutMillis() + WORKER_EXIT_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            future.cancel(true);
            return AttachmentParseProcess.Text.failed(AttachmentParseProcess.Status.TIMEOUT);
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return AttachmentParseProcess.Text.failed(AttachmentParseProcess.Status.TIMEOUT);
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof BusinessException business) throw business;
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new BusinessException(415, "PDF text extraction failed");
        }
    }

    private AttachmentParseProcess.Text extractPdfText(String id, long size) {
        try (InputStream input = storage.open(id, size)) {
            return parseProcess.extractText(input, Math.max(1, parseMaxBytes), Math.max(1, pdfMaxPages),
                    PDF_TEXT_CHARS, parseTimeoutMillis());
        } catch (IOException unavailable) {
            throw new BusinessException(415, "PDF text extraction failed");
        }
    }

    private boolean tryAcquire(Semaphore permits) {
        try {
            return permits.tryAcquire(parseTimeoutMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private long parseTimeoutMillis() {
        return Math.max(1, parseTimeoutMs);
    }

    private Semaphore parsePermits() {
        Semaphore current = parseSemaphore;
        if (current == null) {
            synchronized (this) {
                current = parseSemaphore;
                if (current == null) {
                    current = new Semaphore(Math.max(1, parseConcurrency));
                    parseSemaphore = current;
                }
            }
        }
        return current;
    }

    private ExecutorService parseExecutor() {
        ExecutorService current = parseExecutor;
        if (current == null) {
            synchronized (this) {
                current = parseExecutor;
                if (current == null) {
                    int threads = Math.max(1, parseConcurrency);
                    current = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                            new ArrayBlockingQueue<>(8), runnable -> {
                                Thread thread = new Thread(runnable, "ai-attachment-parse");
                                thread.setDaemon(true);
                                return thread;
                            }, new ThreadPoolExecutor.AbortPolicy());
                    parseExecutor = current;
                }
            }
        }
        return current;
    }

    @PreDestroy
    void shutdownParsing() {
        ExecutorService executor = parseExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private List<Context> contexts(List<AiChatAttachment> source, Long userId) {
        List<Context> result = new ArrayList<>();
        int remaining = CONTEXT_CHARS;
        for (var attachment : source) {
            if (remaining <= 0) break;
            var extraction = AttachmentExtraction.stored(attachment);
            if (!extraction.hasText()) continue;
            // Another active account may read shared history, but never the owner's private key.
            if (isSshKeyAttachment(attachment) && !Objects.equals(attachment.getUploaderUserId(), userId)) continue;
            String text = filter.filter(attachment.getExtractedText());
            int length = prefixLength(text, remaining);
            if (length == 0 || text.isBlank()) continue;
            result.add(new Context(attachment.getId(), filter.filter(attachment.getOriginalName()),
                    text.substring(0, length), length < text.length(), extraction.status().name(),
                    extraction.coverage().name(), extraction.textPages(), extraction.totalPages()));
            remaining -= length;
        }
        return List.copyOf(result);
    }

    private void cleanup(String id) {
        try { storage.delete(id); }
        catch (IOException failure) { /* An unreferenced opaque blob cannot be read through the API. */ }
    }
}
