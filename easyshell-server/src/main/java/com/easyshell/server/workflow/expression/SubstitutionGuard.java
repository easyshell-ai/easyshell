package com.easyshell.server.workflow.expression;

import com.easyshell.server.workflow.model.ValueRange;

import java.util.List;
import java.util.regex.Pattern;

/**
 * L3 segment-level substitution guard (§2.4.4), the last value-level check before dispatch.
 *
 * <p>Check only character spans contributed by parameter values (§2.4.7).
 * Scanning the full script would reject legitimate script-authored constructs,
 * such as {@code $(hostname)}. {@code RenderResult.valueRanges} spans only the
 * replacement values (N2).</p>
 *
 * <p>L3 is essential in raw mode: the command-level risk assessment can rate
 * individually allowed commands LOW even when a parameter introduced an additional
 * shell command. L3 rejects that substitution.</p>
 */
public final class SubstitutionGuard {

    private static final Pattern SUBST = Pattern.compile("\\$\\(|`|\\$\\{");

    private static final Pattern RAW_FORBIDDEN = Pattern.compile("[;|&<>()'\"\\\\#~!$]");

    private SubstitutionGuard() {
    }

    /**
     * @return null if allowed, or the rejection code ({@code SUBSTITUTION_REJECTED} / {@code PARAM_RAW_UNSAFE})
     */
    public static String rejectSubstitution(String rendered, List<ValueRange> ranges) {
        if (rendered == null || ranges == null) {
            return null;
        }
        for (ValueRange r : ranges) {
            if (r.start() < 0 || r.end() > rendered.length() || r.start() >= r.end()) {
                return "SUBSTITUTION_REJECTED";   // Reject invalid ranges.
            }
            String seg = rendered.substring(r.start(), r.end());
            if (SUBST.matcher(seg).find()) {
                return "SUBSTITUTION_REJECTED";   // Both modes reject command substitution.
            }
            if (r.raw()) {
                if (RAW_FORBIDDEN.matcher(seg).find()) {
                    return "PARAM_RAW_UNSAFE";    // Reject shell control characters in raw values.
                }
                if (seg.startsWith("-")) {
                    return "PARAM_RAW_UNSAFE";    // Reject option injection in raw values.
                }
            }
        }
        return null;   // null means the value is allowed.
    }
}
