package com.easyshell.server.websocket;

import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Builds best-effort command lines from terminal keystrokes so the platform can write a
 * TERMINAL_COMMAND audit record. It deliberately does not authorize anything: host access
 * is already gated by the active account and the target Linux account remains the real
 * permission boundary.
 *
 * <p>Interactive line editing is reconstructed where possible; history recall and tab
 * completion are opaque to the server, so the audited line is the input that was sent, not
 * a shell-side execution record. Password prompts are suppressed when the last PTY output
 * looks like one, so interactive secrets are not written to the audit log.</p>
 */
final class TerminalCommandAuditor {
    private static final int MAX_COMMAND_CHARS = 8192;
    private static final int MAX_OUTPUT_TAIL = 1024;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-?]*[ -/]*[@-~]");
    private static final Pattern PASSWORD_PROMPT = Pattern.compile(
            "(?i)(password|passphrase|passwort|mot de passe|contraseña|senha|пароль|パスワード|비밀번호|密码|密碼|口令)"
                    + "[^\\n]{0,80}[:：]\\s*$");

    private final Consumer<String> sink;
    private final StringBuilder line = new StringBuilder();
    private final StringBuilder outputTail = new StringBuilder();
    private boolean bracketedPaste;
    private boolean suppressLine;

    TerminalCommandAuditor(Consumer<String> sink) {
        this.sink = sink;
    }

    synchronized void observeOutput(String data) {
        if (data == null || data.isEmpty()) return;
        outputTail.append(data);
        if (outputTail.length() > MAX_OUTPUT_TAIL) {
            outputTail.delete(0, outputTail.length() - MAX_OUTPUT_TAIL);
        }
        String visible = ANSI.matcher(outputTail).replaceAll("");
        if (PASSWORD_PROMPT.matcher(visible).find()) {
            suppressLine = true;
        }
    }

    synchronized void accept(String data) {
        if (data == null || data.isEmpty()) return;
        for (int index = 0; index < data.length(); index++) {
            char current = data.charAt(index);
            if (current == '\u001B') {
                index = skipEscape(data, index);
                continue;
            }
            if (current == '\r' || current == '\n') {
                if (bracketedPaste) {
                    append('\n');
                } else {
                    flush();
                }
                continue;
            }
            if (current == '\b' || current == 0x7f) {
                if (line.length() > 0) line.deleteCharAt(line.length() - 1);
                continue;
            }
            if (current == 0x15 || current == 0x03) {
                line.setLength(0);
                continue;
            }
            if (current < 0x20 && current != '\t') continue;
            append(current);
        }
    }

    private int skipEscape(String data, int escapeIndex) {
        if (escapeIndex + 1 >= data.length()) return data.length();
        char next = data.charAt(escapeIndex + 1);
        if (next != '[') return Math.min(escapeIndex + 1, data.length() - 1);
        int cursor = escapeIndex + 2;
        while (cursor < data.length() && !(data.charAt(cursor) >= 0x40 && data.charAt(cursor) <= 0x7e)) {
            cursor++;
        }
        if (cursor >= data.length()) return data.length();
        String sequence = data.substring(escapeIndex, cursor + 1);
        if (sequence.endsWith("[200~")) {
            bracketedPaste = true;
        } else if (sequence.endsWith("[201~")) {
            bracketedPaste = false;
        }
        return cursor;
    }

    private void append(char value) {
        if (line.length() >= MAX_COMMAND_CHARS) return;
        line.append(value);
    }

    private void flush() {
        String command = line.toString().trim();
        line.setLength(0);
        if (suppressLine) {
            suppressLine = false;
            return;
        }
        if (command.isEmpty()) return;
        if (command.length() > MAX_COMMAND_CHARS) {
            command = command.substring(0, MAX_COMMAND_CHARS);
        }
        sink.accept(command);
    }
}
