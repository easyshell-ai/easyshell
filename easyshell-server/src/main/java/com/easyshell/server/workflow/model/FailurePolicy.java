package com.easyshell.server.workflow.model;

import java.util.Arrays;

/**
 * Failure policies (§2.8). If upstream policies differ, select the strictest: ABORT &gt; SKIP &gt; PARTIAL.
 */
public enum FailurePolicy {

    /** Fail fast: cancel this node and all unstarted nodes, and mark the run failed. */
    ABORT("abort", 3),

    /** Default skip policy: do not execute this node. Its downstream nodes use their own policies. */
    SKIP("skip", 2),

    /** Continue with partial results: execute this node despite upstream failures and treat failed upstream outputs as absent. */
    PARTIAL("partial", 1);

    private final String code;
    private final int strictness;

    FailurePolicy(String code, int strictness) {
        this.code = code;
        this.strictness = strictness;
    }

    public String code() {
        return code;
    }

    public int strictness() {
        return strictness;
    }

    /** Convert the definition_json string to an enum. Return null for unknown values so callers can fail closed with ABORT. */
    public static FailurePolicy fromCode(String code) {
        if (code == null) {
            return null;
        }
        return Arrays.stream(values()).filter(p -> p.code.equals(code)).findFirst().orElse(null);
    }

    /** Select the strictest policy (§2.8). */
    public static FailurePolicy strictest(FailurePolicy a, FailurePolicy b) {
        FailurePolicy left = a == null ? SKIP : a;
        FailurePolicy right = b == null ? SKIP : b;
        return left.strictness >= right.strictness ? left : right;
    }
}
