package com.easyshell.server.ai.team.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TeamDigestsTest {
    @TempDir Path directory;

    @Test void missingSharedKeyFailsClosed() {
        var digests = new TeamDigests(new ObjectMapper(), "", 1);
        assertEquals("IDEMPOTENCY_CONFIGURATION_UNAVAILABLE",
                assertThrows(TeamFailure.class, () -> digests.lookup("a")).getMessage());
    }

    @Test void stableAcrossWritersAndDoesNotTrimOrFoldKeys() throws Exception {
        Path key = directory.resolve("lookup-key");
        Files.write(key, new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var a = new TeamDigests(new ObjectMapper(), key.toString(), 1);
        var b = new TeamDigests(new ObjectMapper(), key.toString(), 1);
        assertEquals(a.lookup("Ab"), b.lookup("Ab"));
        assertNotEquals(a.lookup("Ab"), a.lookup("ab"));
        assertNotEquals(a.lookup("Ab"), a.lookup(" Ab"));
        assertEquals(a.request("SEND_MESSAGE", "s", Map.of("a", 1, "b", 2), 1),
                b.request("SEND_MESSAGE", "s", Map.of("b", 2, "a", 1), 1));
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"));
        var insecure = new TeamDigests(new ObjectMapper(), key.toString(), 1);
        assertThrows(TeamFailure.class, () -> insecure.lookup("Ab"));
        // A running writer never silently adopts a replacement lookup namespace.
        assertEquals(a.lookup("Ab"), b.lookup("Ab"));
    }
}
