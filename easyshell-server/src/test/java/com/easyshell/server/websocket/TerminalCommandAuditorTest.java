package com.easyshell.server.websocket;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TerminalCommandAuditorTest {
    private final List<String> commands = new ArrayList<>();
    private final TerminalCommandAuditor auditor = new TerminalCommandAuditor(commands::add);

    @Test
    void recordsCompleteInteractiveCommands() {
        auditor.accept("ls -la\r");
        auditor.accept("echo hello\n");
        assertEquals(List.of("ls -la", "echo hello"), commands);
    }

    @Test
    void handlesBackspaceAndLineKill() {
        auditor.accept("echo hellp\u007f\r");
        auditor.accept("discard me\u0015echo ok\r");
        assertEquals(List.of("echo hell", "echo ok"), commands);
    }

    @Test
    void ignoresEscapeSequencesAndSupportsBracketedPaste() {
        auditor.accept("\u001b[Awhoami\r");
        auditor.accept("\u001b[200~printf one\nprintf two\u001b[201~\r");
        assertEquals(List.of("whoami", "printf one\nprintf two"), commands);
    }

    @Test
    void suppressesTheLineAfterAPasswordPrompt() {
        auditor.observeOutput("[sudo] password for operator: ");
        auditor.accept("not-in-audit\r");
        auditor.accept("whoami\r");
        assertEquals(List.of("whoami"), commands);
    }

    @Test
    void ignoresEmptyLines() {
        auditor.accept("\r\n  \r");
        assertEquals(List.of(), commands);
    }
}
