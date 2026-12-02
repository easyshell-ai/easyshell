package com.easyshell.server.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AgentInstallScriptTest {
    @Test
    void renderedInstallerUsesPrivatePathsAndSystemdLifecycle() {
        String script = AgentInstallScript.render("https://shell.example.test", "a".repeat(43));
        assertTrue(script.contains("BOOTSTRAP_TOKEN='a"));
        assertTrue(script.contains("X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN"));
        assertTrue(script.contains("STATE=\"$ROOT/state\""));
        assertTrue(script.contains("$STATE/bootstrap-token"));
        assertTrue(script.contains("$STATE/agent-token"));
        assertTrue(script.contains("$STATE/enrollment-token"));
        assertTrue(script.contains("agent.allow-insecure-http") || script.contains("allow-insecure-http: true"));
        assertTrue(script.contains("sha256sum"));
        assertTrue(script.contains("systemctl daemon-reload"));
        assertTrue(script.contains("Restart=always"));
        assertTrue(script.contains("existing installation was found"));
        assertTrue(script.contains("local Agent ID mismatch"));
        assertTrue(script.contains("cannot verify local Agent ID"));
        assertTrue(script.contains("backups/$STAMP"));
        assertFalse(script.contains("?token="));
        assertFalse(script.contains("registration-secret"));
    }
}
