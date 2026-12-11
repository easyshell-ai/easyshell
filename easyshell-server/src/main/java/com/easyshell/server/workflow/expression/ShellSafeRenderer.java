package com.easyshell.server.workflow.expression;

import com.easyshell.server.workflow.engine.NodeFailedException;
import com.easyshell.server.workflow.model.RenderResult;
import com.easyshell.server.workflow.model.ValueRange;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * L2 quoted rendering (§2.4.4, v3).
 *
 * <p>Quote values by default so shell syntax stays literal, including any embedded
 * single quote. Record ranges as the output is appended; each range covers only
 * its replacement value so L3 does not inspect preceding script text (N2).
 * Reject malformed placeholder-like tokens with PARAM_SLOT_MALFORMED so the
 * dispatcher cannot later apply a second, unquoted parameter substitution (MF-3).</p>
 */
public final class ShellSafeRenderer {

    /**
     * Allow Unicode letters, digits, and combining marks plus reviewed ASCII
     * punctuation for common inputs such as paths, addresses, dates, and apostrophes.
     * Shell control characters and substitution syntax are excluded.
     */
    private static final Pattern SAFE_VALUE =
            Pattern.compile("^[\\p{L}\\p{N}\\p{M}._:@%/=,+'\\- ]{1,256}$");

    /** Placeholder grammar from §2.3: an uppercase initial letter and an optional :raw suffix. */
    private static final Pattern SLOT =
            Pattern.compile("\\{\\{\\s*([A-Z][A-Z0-9_]*)(?::(raw))?\\s*}}");

    /** Match the broader ScriptParameterUtils.PARAM_PATTERN grammar only to detect malformed placeholders. */
    private static final Pattern LOOSE_SLOT = Pattern.compile("\\{\\{\\s*(\\w+)\\s*}}");

    private ShellSafeRenderer() {
    }

    public static RenderResult render(String script, Map<String, String> values, Set<String> rawParams) {
        if (script == null) {
            return new RenderResult(null, List.of());
        }
        // Fail closed on any placeholder-like token that does not match the supported syntax.
        Matcher loose = LOOSE_SLOT.matcher(script);
        while (loose.find()) {
            if (!SLOT.matcher(loose.group(0)).matches()) {
                throw new NodeFailedException("PARAM_SLOT_MALFORMED",
                        "占位符 " + loose.group(0) + " 不合规：NAME 必须匹配 ^[A-Z][A-Z0-9_]*$");
            }
        }

        Matcher m = SLOT.matcher(script);
        StringBuilder sb = new StringBuilder();
        List<ValueRange> valueRanges = new ArrayList<>();
        int lastEnd = 0;
        while (m.find()) {
            sb.append(script, lastEnd, m.start());           // 1. Append the original text between placeholders before adding the replacement (N2).
            String name = m.group(1);
            String value = values.get(name);
            if (value == null) {
                throw new NodeFailedException("PARAM_MISSING", "缺少参数 " + name);
            }
            boolean raw = m.group(2) != null;
            String out = raw ? value : singleQuote(value);    // 2. L2 uses single quoting by default and leaves raw values unquoted.
            int start = sb.length();                         // 3. The range covers only the replacement value.
            sb.append(out);
            valueRanges.add(new ValueRange(start, sb.length(), raw));
            lastEnd = m.end();
        }
        sb.append(script, lastEnd, script.length());
        return new RenderResult(sb.toString(), valueRanges);
    }

    /** Single-quote the value and escape embedded apostrophes so shell syntax is treated as literal text. */
    public static String singleQuote(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    /** Return placeholder names in first-occurrence order, including names used with the :raw suffix. */
    public static Set<String> slotNames(String script) {
        Set<String> names = new java.util.LinkedHashSet<>();
        if (script == null) {
            return names;
        }
        Matcher m = SLOT.matcher(script);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    /** Return names used in {{NAME:raw}} placeholders. */
    public static Set<String> rawSlotNames(String script) {
        Set<String> names = new java.util.LinkedHashSet<>();
        if (script == null) {
            return names;
        }
        Matcher m = SLOT.matcher(script);
        while (m.find()) {
            if (m.group(2) != null) {
                names.add(m.group(1));
            }
        }
        return names;
    }

    /**
     * Valid placeholder names match ^[A-Z][A-Z0-9_]*$ and may have a :raw suffix.
     * Reject only tokens that look like placeholders but do not meet this grammar.
     */
    public static boolean isWellFormedSlot(String slot) {
        return slot != null && SLOT.matcher(slot).matches();
    }

    /** Return the original text of broadly matched placeholders for publish-time detection of malformed tokens. */
    public static List<String> looseSlots(String script) {
        List<String> slots = new ArrayList<>();
        if (script == null) {
            return slots;
        }
        Matcher m = LOOSE_SLOT.matcher(script);
        while (m.find()) {
            slots.add(m.group(0));
        }
        return slots;
    }
}
