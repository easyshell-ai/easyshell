package com.easyshell.server.workflow.graph;

import java.util.ArrayList;
import java.util.List;

/**
 * Validation issue shown in the publication issues panel (§11.1).
 *
 * @param severity ERROR blocks publication or execution; WARNING permits publication and is marked yellow in the UI
 * @param code stable error code, such as GRAPH_CYCLE, NODE_KEY_DUPLICATE, or EDGE_TYPE_INCOMPATIBLE
 * @param message human-readable message without script text or parameter values
 * @param nodeKey related node, or null for a definition-level issue
 */
public record ValidationIssue(Severity severity, String code, String message, String nodeKey) {

    public enum Severity {
        ERROR, WARNING
    }

    public static ValidationIssue error(String code, String message, String nodeKey) {
        return new ValidationIssue(Severity.ERROR, code, message, nodeKey);
    }

    public static ValidationIssue warning(String code, String message, String nodeKey) {
        return new ValidationIssue(Severity.WARNING, code, message, nodeKey);
    }

    /** Collector shared by {@code NodeExecutor.validate} and DagValidator. */
    public static class Sink {
        private final List<ValidationIssue> issues = new ArrayList<>();

        public void error(String code, String message, String nodeKey) {
            issues.add(ValidationIssue.error(code, message, nodeKey));
        }

        public void warning(String code, String message, String nodeKey) {
            issues.add(ValidationIssue.warning(code, message, nodeKey));
        }

        public void add(ValidationIssue issue) {
            issues.add(issue);
        }

        public List<ValidationIssue> issues() {
            return issues;
        }

        public boolean hasError() {
            return issues.stream().anyMatch(i -> i.severity() == Severity.ERROR);
        }
    }
}
