package com.easyshell.server.ai.attachment;

import com.easyshell.server.ai.attachment.entity.AiChatAttachment;
import com.easyshell.server.ai.attachment.repository.AiChatAttachmentRepository.Binding;
import com.easyshell.server.ai.orchestrator.ContinuationPayload;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Server-only provenance for material already rendered into the current conversation. */
public final class AttachmentInputs<T> extends AbstractList<T> {
    private static final String KEY = "attachmentInputs";

    record Version(String id, String source, String session, Long message, Long uploader,
                   String name, String type, AttachmentStorage.Stamp stamp) {
        static Version capture(AiChatAttachment file, AttachmentStorage storage) throws IOException {
            return new Version(file.getId(), file.getSourceId(), file.getSessionId(), file.getMessageId(),
                    file.getUploaderUserId(), file.getOriginalName(), file.getMediaType(),
                    storage.stamp(file.storageId(), file.getSizeBytes()));
        }

        boolean matches(Binding binding) {
            return session.equals(binding.getSessionId()) && message.equals(binding.getMessageId())
                    && uploader.equals(binding.getUploaderUserId()) && name.equals(binding.getOriginalName())
                    && type.equals(binding.getMediaType()) && stamp.size() == binding.getSizeBytes()
                    && Objects.equals(source, binding.getSourceId());
        }
    }

    // Preserve the existing list API and JSON shape. Only the opaque proof goes into message metadata.
    private final List<T> values;
    private final Proof proof;

    AttachmentInputs(List<T> values, Long actor, List<Version> versions) {
        this.values = List.copyOf(values);
        this.proof = new Proof(actor, List.copyOf(versions));
    }

    @Override public T get(int index) { return values.get(index); }
    @Override public int size() { return values.size(); }

    private static final class Proof {
        private final Long actor;
        private final List<Version> versions;

        private Proof(Long actor, List<Version> versions) {
            this.actor = actor;
            this.versions = versions;
        }
    }

    public static Map<String, Object> metadata(List<?> data, Long mediaMessageId) {
        var proof = data instanceof AttachmentInputs<?> inputs ? inputs.proof : new Proof(null, List.of());
        return mediaMessageId == null
                ? Map.of(KEY, proof, ContinuationPayload.REFERENCE, ContinuationPayload.ATTACHMENT)
                : Map.of(KEY, proof, ContinuationPayload.USER_MESSAGE_ID, mediaMessageId,
                        "attachmentMessageId", mediaMessageId);
    }

    static void collect(List<Message> history, Long actor, Set<Version> versions) {
        for (var message : history) {
            if (!(message instanceof UserMessage user)) continue;
            var metadata = user.getMetadata();
            boolean reference = ContinuationPayload.ATTACHMENT.equals(metadata.get(ContinuationPayload.REFERENCE));
            if (!reference && user.getMedia().isEmpty() && !metadata.containsKey("attachmentMessageId")) continue;
            if (!(metadata.get(KEY) instanceof Proof proof) || !actor.equals(proof.actor)
                    || proof.versions.isEmpty() || reference != user.getMedia().isEmpty()) {
                throw unavailable();
            }
            for (var version : proof.versions) {
                if (!reference && (!version.message().equals(metadata.get("attachmentMessageId"))
                        || !version.message().equals(metadata.get(ContinuationPayload.USER_MESSAGE_ID)))) throw unavailable();
                versions.add(version);
            }
        }
    }

    static BusinessException unavailable() {
        return BusinessException.coded(409, "ATTACHMENT_MATERIAL_UNAVAILABLE");
    }
}
