package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository.Binding;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.AbstractList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Server-only provenance for material already rendered into the current conversation. */
public final class AttachmentInputs<T> extends AbstractList<T> {
    private static final String KEY = "attachmentInputs";

    public enum Kind { TEXT, IMAGE, PDF_PAGE }
    public record Part(String attachmentId, String revision, Kind kind, Integer page, String sha256) {}
    public record Evidence(String sessionId, Long messageId, List<Part> attachments) {
        public Evidence { attachments = List.copyOf(attachments); }
    }

    record Version(String id, String source, String session, Long message, Long uploader,
                   String name, String type, String parseStatus, Integer textPages, Integer totalPages,
                   AttachmentStorage.Stamp stamp) {
        static Version capture(AiChatAttachment file, AttachmentStorage storage) throws IOException {
            return new Version(file.getId(), file.getSourceId(), file.getSessionId(), file.getMessageId(),
                    file.getUploaderUserId(), file.getOriginalName(), file.getMediaType(),
                    file.getParseStatus(), file.getTextPages(), file.getTotalPages(),
                    storage.stamp(file.storageId(), file.getSizeBytes()));
        }

        boolean matches(Binding binding) {
            return session.equals(binding.getSessionId()) && message.equals(binding.getMessageId())
                    && uploader.equals(binding.getUploaderUserId()) && name.equals(binding.getOriginalName())
                    && type.equals(binding.getMediaType()) && stamp.size() == binding.getSizeBytes()
                    && Objects.equals(parseStatus, binding.getParseStatus())
                    && Objects.equals(textPages, binding.getTextPages())
                    && Objects.equals(totalPages, binding.getTotalPages())
                    && Objects.equals(source, binding.getSourceId());
        }

        // The immutable blob and its observed stamp identify a revision. Never export storage details.
        Part part(Kind kind, Integer page, byte[] rendered) {
            String revision = (source == null ? id : source) + '\0' + stamp.fileKey() + '\0'
                    + stamp.modified() + '\0' + stamp.size();
            return new Part(id, digest(revision.getBytes(StandardCharsets.UTF_8)), kind, page, digest(rendered));
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    // Preserve the existing list API and JSON shape. Only the opaque proof goes into message metadata.
    private final List<T> values;
    private final Proof proof;

    AttachmentInputs(List<T> values, Long actor, List<Version> versions, List<Part> parts) {
        this.values = List.copyOf(values);
        if (values.size() != parts.size()) throw unavailable();
        var first = versions.isEmpty() ? null : versions.get(0);
        this.proof = new Proof(actor, List.copyOf(versions), first == null ? null
                : new Evidence(first.session(), first.message(), parts));
    }

    @Override public T get(int index) { return values.get(index); }
    @Override public int size() { return values.size(); }

    private static final class Proof {
        private final Long actor;
        private final List<Version> versions;
        private final Evidence evidence;

        private Proof(Long actor, List<Version> versions, Evidence evidence) {
            this.actor = actor;
            this.versions = versions;
            this.evidence = evidence;
        }
    }

    public static Map<String, Object> userMetadata(String sessionId, Long messageId) {
        return Map.of(KEY, new Proof(null, List.of(), new Evidence(sessionId, messageId, List.of())),
                ContinuationPayload.USER_MESSAGE_ID, messageId);
    }

    public static Map<String, Object> metadata(List<?> data, Long mediaMessageId) {
        var proof = data instanceof AttachmentInputs<?> inputs ? inputs.proof : new Proof(null, List.of(), null);
        return mediaMessageId == null
                ? Map.of(KEY, proof, ContinuationPayload.REFERENCE, ContinuationPayload.ATTACHMENT)
                : Map.of(KEY, proof, ContinuationPayload.USER_MESSAGE_ID, mediaMessageId,
                        "attachmentMessageId", mediaMessageId);
    }

    /** Null for synthetic inputs. A material reference has its own proof, separate from the user's media. */
    public static Evidence evidence(UserMessage user, Long actor) {
        var proof = checked(user, actor);
        return proof == null ? null : proof.evidence;
    }

    static void collect(List<Message> history, Long actor, Set<Version> versions) {
        for (var message : history) {
            if (!(message instanceof UserMessage user)) continue;
            var proof = checked(user, actor);
            if (proof != null) versions.addAll(proof.versions);
        }
    }

    private static Proof checked(UserMessage user, Long actor) {
        var metadata = user.getMetadata();
        boolean reference = ContinuationPayload.ATTACHMENT.equals(metadata.get(ContinuationPayload.REFERENCE));
        boolean media = !user.getMedia().isEmpty() || metadata.containsKey("attachmentMessageId");
        if (!reference && !media && !metadata.containsKey(KEY)) return null;
        if (!(metadata.get(KEY) instanceof Proof proof) || proof.evidence == null) throw unavailable();
        var evidence = proof.evidence;
        if (!reference && !evidence.messageId().equals(metadata.get(ContinuationPayload.USER_MESSAGE_ID))) throw unavailable();
        if (!reference && !media && proof.versions.isEmpty()) return proof;
        if (reference == media || actor == null || !actor.equals(proof.actor) || proof.versions.isEmpty()) throw unavailable();
        for (var version : proof.versions) {
            if (!version.session().equals(evidence.sessionId()) || !version.message().equals(evidence.messageId())) throw unavailable();
        }
        if (media && (!evidence.messageId().equals(metadata.get("attachmentMessageId"))
                || evidence.attachments().size() != user.getMedia().size())) throw unavailable();
        for (int i = 0; i < evidence.attachments().size(); i++) {
            var part = evidence.attachments().get(i);
            if (reference != (part.kind() == Kind.TEXT)) throw unavailable();
            if (media) {
                String id = part.page() == null ? part.attachmentId() : part.attachmentId() + "-page-" + part.page();
                if (!id.equals(user.getMedia().get(i).getId())) throw unavailable();
            }
        }
        return proof;
    }

    static BusinessException unavailable() {
        return BusinessException.coded(409, "ATTACHMENT_MATERIAL_UNAVAILABLE");
    }
}
