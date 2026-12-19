package com.easyshell.server.ai.tool;

/** The source is the submitted URL, even when the response followed a redirect. */
public record WebFetchResult(String sourceUrl, String title, String body, int extractedChars,
                             boolean byteTruncated, Failure error) {
    public enum Code {
        WEB_FETCH_DISABLED, WEB_FETCH_INVALID_URL, WEB_FETCH_BUSY, WEB_FETCH_TIMEOUT,
        WEB_FETCH_INTERRUPTED, WEB_FETCH_BLOCKED, WEB_FETCH_DNS_FAILED,
        WEB_FETCH_REDIRECT_REJECTED, WEB_FETCH_HTTP_FAILED, WEB_FETCH_FAILED
    }

    public record Failure(Code code, String message) {}

    public static WebFetchResult success(String sourceUrl, String title, String text,
                                         int maxChars, boolean byteTruncated) {
        int end = Math.min(text.length(), maxChars);
        if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return new WebFetchResult(sourceUrl, title, text.substring(0, end), text.length(), byteTruncated, null);
    }

    public static WebFetchResult failure(Code code, String message) {
        return new WebFetchResult(null, null, null, 0, false, new Failure(code, message));
    }

    public boolean succeeded() {
        return error == null;
    }

    public boolean truncated() {
        return byteTruncated || (succeeded() && extractedChars > body.length());
    }

    /** Model-facing presentation only; never included in the editable body. */
    String text() {
        if (!succeeded()) return error.message();
        String header = "【网页标题】" + title + "\n【来源 URL】" + sourceUrl + "\n【正文内容】";
        if (byteTruncated) return header + "\n" + body + "\n... [内容已截断]";
        if (truncated()) return header + "\n" + body + "\n... [内容已截断，共 " + extractedChars + " 字符]";
        if (body.isBlank()) return header + "（页面无文本内容）";
        return header + "\n" + body;
    }
}
