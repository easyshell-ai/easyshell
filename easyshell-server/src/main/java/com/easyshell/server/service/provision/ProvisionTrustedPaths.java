package com.easyshell.server.service.provision;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;

/** Local deployment-owned inputs. Root sticky directories may protect private children. */
final class ProvisionTrustedPaths {
    private ProvisionTrustedPaths() {}

    static long deploymentUid() throws IOException {
        return ((Number) Files.getAttribute(Path.of("/proc/self"), "unix:uid")).longValue();
    }

    static void validate(Path input, boolean privateLeaf) throws IOException {
        Path path = canonicalInput(input);
        long uid = deploymentUid();
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("UNTRUSTED_LOCAL_SYMLINK");
            long owner = ((Number) Files.getAttribute(current, "unix:uid", LinkOption.NOFOLLOW_LINKS)).longValue();
            int mode = ((Number) Files.getAttribute(current, "unix:mode", LinkOption.NOFOLLOW_LINKS)).intValue();
            if (owner != uid && owner != 0) throw new IOException("UNTRUSTED_LOCAL_OWNER");
            boolean writable = (mode & 0022) != 0;
            boolean protectedSticky = owner == 0 && (mode & 01000) != 0 && !current.equals(path);
            if (writable && !protectedSticky) throw new IOException("UNTRUSTED_LOCAL_WRITE_PERMISSIONS");
            if (current.equals(path) && (owner != uid || (privateLeaf && (mode & 0077) != 0)))
                throw new IOException("PRIVATE_DEPLOYMENT_PATH_REQUIRED");
        }
    }

    static void createPrivateDirectory(Path path) throws IOException {
        path = canonicalInput(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Path parent = path.getParent();
            if (parent == null) throw new IOException("INVALID_RUNTIME_DIRECTORY");
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) createPrivateDirectory(parent);
            validate(parent, false);
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        validate(path, true);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(path).equals(PosixFilePermissions.fromString("rwx------")))
            throw new IOException("PRIVATE_RUNTIME_DIRECTORY_REQUIRED");
    }

    static byte[] read(Path path, int maximum, boolean privateLeaf) throws IOException {
        path=canonicalInput(path);
        validate(path, privateLeaf);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("REGULAR_FILE_REQUIRED");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximum + 1);
            if (bytes.length == 0 || bytes.length > maximum) throw new IOException("LOCAL_INPUT_SIZE_INVALID");
            return bytes;
        }
    }
    static Path canonicalInput(Path input)throws IOException{
        for(Path part:input)if(part.toString().equals("..")||part.toString().equals("."))throw new IOException("NONCANONICAL_LOCAL_PATH");
        return input.toAbsolutePath();
    }
}
