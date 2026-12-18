package com.easyshell.server.ai.attachment;

import org.springframework.ai.chat.messages.UserMessage;

import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.FileTime;
import java.util.List;

public final class AttachmentMessageFixture {
    private AttachmentMessageFixture() {}

    public static UserMessage text(long actor, String session, long messageId, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        var stamp = new AttachmentStorage.Stamp("fixture", FileTime.fromMillis(1), bytes.length);
        var version = new AttachmentInputs.Version("file", null, session, messageId, actor, "private.txt", "text/plain",
                "TEXT_EXTRACTED", null, null, stamp);
        var inputs = new AttachmentInputs<>(List.of(text), actor, List.of(version),
                List.of(version.part(AttachmentInputs.Kind.TEXT, null, bytes)));
        return UserMessage.builder().text(text).metadata(AttachmentInputs.metadata(inputs, null)).build();
    }
}
