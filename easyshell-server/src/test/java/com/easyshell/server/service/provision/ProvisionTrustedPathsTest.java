package com.easyshell.server.service.provision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import static org.assertj.core.api.Assertions.*;

class ProvisionTrustedPathsTest {
    @TempDir Path directory;
    @Test void privateBytesAreReadOnceAndUnsafeWritesAndSymlinksRejected()throws Exception{
        Path trust=directory.resolve("known_hosts");
        Files.writeString(trust,"synthetic-key");
        Files.setPosixFilePermissions(trust,PosixFilePermissions.fromString("rw-------"));
        byte[] frozen=ProvisionTrustedPaths.read(trust,1024,true);
        Files.writeString(trust,"changed");
        assertThat(new String(frozen,java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("synthetic-key");
        Files.setPosixFilePermissions(trust,PosixFilePermissions.fromString("rw-rw----"));
        assertThatThrownBy(()->ProvisionTrustedPaths.read(trust,1024,true)).hasMessage("UNTRUSTED_LOCAL_WRITE_PERMISSIONS");
        Path link=directory.resolve("linked");Files.createSymbolicLink(link,trust);
        assertThatThrownBy(()->ProvisionTrustedPaths.read(link,1024,true)).hasMessage("UNTRUSTED_LOCAL_SYMLINK");
        assertThatThrownBy(()->ProvisionTrustedPaths.read(directory.resolve("linked/../known_hosts"),1024,true)).hasMessage("NONCANONICAL_LOCAL_PATH");
    }
}
