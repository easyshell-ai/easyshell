package com.easyshell.server.workflow.model;

import java.util.Arrays;

/**
 * The nine Workflow 2.0 node types plus llm, classifier, and code from Workflow 2.1.
 *
 * <p>Store each enum's {@link #code()} string in definition_json (§3.3).
 * {@code human-confirm} is an approval {@code config.mode}, not a distinct node type.
 * It reuses the approval row and suspend/resume state machine without adding tables or states.</p>
 *
 * <p>The five original types (script-exec, condition, notify, approval, and wait)
 * remain compatible without a schemaVersion increase. Start and end are actual
 * graph nodes; legacy workflows may omit them and receive only a warning.</p>
 */
public enum NodeType {

    /** Start: read inputs declared by {@code definition.variables} from {@code run.input.*} into the node output. */
    START("start"),

    /** Script execution: create a Task using createAndDispatch, including its audit trail, logs, and watchdog. */
    SCRIPT_EXEC("script-exec"),

    /** Transform: map configured names to values using {@code config.mappings}. */
    TRANSFORM("transform"),

    /** Condition: write the expression result to output.result and gate outgoing edges by their true or false sourceHandle (§2.11). */
    CONDITION("condition"),

    /** AI analysis: interpret upstream operational data without executing commands or dispatching tasks. */
    AI_ANALYZE("ai-analyze"),

    /** LLM: generate text or JSON from a prompt template without executing commands or dispatching tasks. */
    LLM("llm"),

    /** Classifier: return a class and reason, then route through the class's dynamic handle. */
    CLASSIFIER("classifier"),

    /** Code: transform data with JavaScript or Python in a separate sandbox without access to host files, networking, or processes. */
    CODE("code"),

    /** Notify: deliver through ChannelMessageRouter.pushMessage. */
    NOTIFY("notify"),

    /** Human approval: suspend the run. The database is authoritative, with in-process wakeups and a ten-second fallback scan. */
    APPROVAL("approval"),

    /** Wait: resume after durationSec, checking for cancellation during the sleep loop without busy-waiting. */
    WAIT("wait"),

    /** End: build the final workflow output from {@code config.outputs}. */
    END("end");

    private final String code;

    NodeType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** Resolve a definition_json code to an enum value, returning null for an unknown node type. */
    public static NodeType fromCode(String code) {
        if (code == null) {
            return null;
        }
        return Arrays.stream(values()).filter(t -> t.code.equals(code)).findFirst().orElse(null);
    }
}
