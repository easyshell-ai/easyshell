package com.easyshell.server.ai.attachment;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.util.Set;
import java.util.UUID;

@Component
public class AttachmentStorage {
    private final Path configuredRoot;

    public AttachmentStorage(@Value("${easyshell.ai.attachments.directory:./data/chat-attachments}") String directory) {
        configuredRoot = Path.of(directory).toAbsolutePath().normalize();
    }

    public static void requireId(String id) {
        try {
            if (id == null || !UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, "Invalid attachment id");
        }
    }

    private Path file(String id) throws IOException {
        requireId(id);
        Files.createDirectories(configuredRoot);
        for (Path part = configuredRoot; part != null; part = part.getParent()) {
            if (Files.isSymbolicLink(part)) throw new IOException("Attachment directory contains a symbolic link");
        }
        Path root = configuredRoot.toRealPath();
        Path file = root.resolve(id + ".blob").normalize();
        if (!file.getParent().equals(root)) throw new IOException("Invalid attachment location");
        return file;
    }

    public void write(String id, byte[] bytes) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(file(id),
                Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
        }
    }

    public byte[] read(String id, long expectedSize) throws IOException {
        if (expectedSize < 1 || expectedSize > AttachmentService.HARD_MAX_BYTES) throw new IOException("Invalid size");
        Path target = file(id);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Attachment is not a regular file");
        try (SeekableByteChannel channel = Files.newByteChannel(target,
                Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            if (channel.size() != expectedSize) throw new IOException("Attachment size changed");
            ByteBuffer buffer = ByteBuffer.allocate((int) expectedSize);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) throw new IOException("Incomplete attachment");
            }
            if (channel.read(ByteBuffer.allocate(1)) != -1) throw new IOException("Attachment size changed");
            return buffer.array();
        }
    }

    public void delete(String id) throws IOException {
        Files.deleteIfExists(file(id));
    }
}
