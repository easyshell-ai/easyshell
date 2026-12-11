package com.easyshell.server.workflow.expression;

import java.util.regex.Pattern;

/**
 * L1 value policy (§2.4.4). Check individual values before rendering and fail
 * the node without dispatch if a value is out of bounds.
 *
 * <p>In v2, L1 checked the raw character set, which made L3 unreachable for raw
 * values. In v3, L1 checks for empty values, newlines, and control characters;
 * L3 checks raw values for structural shell syntax. Both checks are reachable
 * and tested. L3 is essential because the command-level risk assessment can
 * rate individual allowed commands LOW even when a value introduced an
 * additional command.</p>
 */
public final class WorkflowValuePolicy {

    /** Value-policy limit in characters (§2.4.8, N7-j), separate from the 8192-byte channel limit. */
    public static final int MAX_CHARS = 256;

    private static final Pattern SAFE_VALUE =
            Pattern.compile("^[\\p{L}\\p{N}\\p{M}._:@%/=,+'\\- ]{1,256}$");

    private WorkflowValuePolicy() {
    }

    public enum ValueDisposition {
        ACCEPT, REJECT
    }

    public static ValueDisposition check(String name, String value, boolean raw) {
        if (value == null || value.isEmpty()) {
            return ValueDisposition.REJECT;   // Reject empty strings unconditionally.
        }
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return ValueDisposition.REJECT;   // Reject newlines unconditionally.
        }
        for (int i = 0; i < value.length(); i++) {                               // Reject control characters unconditionally.
            if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7F) {
                return ValueDisposition.REJECT;
            }
        }
        if (raw) {
            return ValueDisposition.ACCEPT;          // L3 checks the raw character set so that check remains reachable.
        }
        return SAFE_VALUE.matcher(value).matches() ? ValueDisposition.ACCEPT : ValueDisposition.REJECT;
    }

    /** Index of the first out-of-bounds character for an error naming the parameter and position; -1 when valid. */
    public static int firstOffendingChar(String value) {
        if (value == null || value.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '\n' || c == '\r' || !SAFE_VALUE.matcher(String.valueOf(c)).matches()) {
                return i;
            }
        }
        return -1;
    }
}
