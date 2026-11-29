package com.easyshell.server.hostsecurity.report;

/** A renderer failure with a bounded, user-visible reason; the report row becomes FAILED. */
public class ReportRenderException extends RuntimeException {
    public ReportRenderException(String message) {
        super(message);
    }

    public ReportRenderException(String message, Throwable cause) {
        super(message, cause);
    }
}
