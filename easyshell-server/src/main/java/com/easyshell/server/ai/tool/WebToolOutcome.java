package com.easyshell.server.ai.tool;

/** Status is set at the decision site, never inferred from localized or remote text. */
public record WebToolOutcome(boolean succeeded, String text) {
    static WebToolOutcome success(String text) { return new WebToolOutcome(true, text); }
    static WebToolOutcome failure(String text) { return new WebToolOutcome(false, text); }
}
