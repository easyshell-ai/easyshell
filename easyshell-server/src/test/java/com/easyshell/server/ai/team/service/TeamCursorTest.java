package com.easyshell.server.ai.team.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class TeamCursorTest {
    @TempDir Path directory;

    @Test void bindsSessionFilterAndStreamAndPreservesLongPrecision() throws Exception {
        var key = directory.resolve("key"); Files.write(key, new byte[32]);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        var json = new ObjectMapper(); var cursors = new TeamCursor(json, new TeamDigests(json, key.toString(), 1));
        var position = new TeamCursor.Position("messages", "s", "t", Long.MAX_VALUE, 9007199254740993L);
        String encoded = cursors.encode(position);
        assertEquals(position, cursors.decode(encoded, "messages", "s", "t"));
        assertThrows(TeamFailure.class, () -> cursors.decode(encoded, "events", "s", "t"));
        assertThrows(TeamFailure.class, () -> cursors.decode(encoded, "messages", "other", "t"));
        assertThrows(TeamFailure.class, () -> cursors.decode(encoded, "messages", "s", null));
        assertThrows(TeamFailure.class, () -> cursors.decode(encoded + "a", "messages", "s", "t"));
    }
}
