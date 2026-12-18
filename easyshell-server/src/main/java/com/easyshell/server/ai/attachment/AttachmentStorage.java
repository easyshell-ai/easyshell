package com.easyshell.server.ai.attachment;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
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

    /**
     * Streams the upload straight to disk while counting bytes. A file that exceeds the limit
     * is removed before the 413 is raised, so an oversized upload leaves no residue.
     */
    public long writeFrom(String id, InputStream input, long maxBytes) throws IOException {
        Path target = file(id);
        OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        long total = 0;
        try (OutputStream out = output) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read == 0) continue;
                total += read;
                if (total > maxBytes) {
                    throw new BusinessException(413, "Attachment is too large");
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(target);
            throw failure;
        }
        return total;
    }

    /** First bytes are enough for magic checks; the rest is never loaded into heap. */
    public byte[] readPrefix(String id, int length) throws IOException {
        if (length < 0 || length > 64) throw new IOException("Invalid prefix length");
        Path target = file(id);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Attachment is not a regular file");
        try (InputStream input = Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return input.readNBytes(length);
        }
    }

    /** Opens the stored blob for streaming consumers (download, PDFBox). */
    public InputStream open(String id, long expectedSize) throws IOException {
        if (expectedSize < 1) throw new IOException("Invalid size");
        Path target = file(id);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Attachment is not a regular file");
        if (Files.size(target) != expectedSize) throw new IOException("Attachment size changed");
        return Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    record Stamp(Object fileKey, FileTime modified, long size) {}

    /** Blobs are created once. Detect deletion, replacement and truncation without reading the body. */
    Stamp stamp(String id, long expectedSize) throws IOException {
        Path target = file(id);
        var attributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || expectedSize <= 0 || attributes.size() != expectedSize
                || !Files.isReadable(target)) throw new IOException("Attachment unavailable");
        return new Stamp(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
    }

    public byte[] read(String id, long expectedSize) throws IOException {
        if (expectedSize < 1 || expectedSize > AttachmentService.MAX_BYTES) throw new IOException("Invalid size");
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
