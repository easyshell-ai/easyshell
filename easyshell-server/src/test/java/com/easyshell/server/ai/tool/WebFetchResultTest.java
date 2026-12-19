package com.easyshell.server.ai.tool;

import com.easyshell.server.ai.config.AgenticConfigService;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebFetchResultTest {
    private static final String SOURCE = "https://example.test/start";

    private WebFetchResult extract(String html, int bytes, int chars) throws IOException {
        var entity = new StringEntity(html, ContentType.TEXT_HTML.withCharset(StandardCharsets.UTF_8));
        return WebFetchTool.extractText(entity, "https://example.test/final", SOURCE, bytes, chars);
    }

    @Test
    void headingsAndNoticesArePageDataEvenAtBothExactLimits() throws IOException {
        String body = "before 【正文内容】 ... [内容已截断，共 9000 字符] after";
        String html = "<title>【正文内容】 [内容已截断</title><body><nav>skip</nav><p>" + body
                + "</p><script>skip()</script></body>";
        var result = extract(html, html.getBytes(StandardCharsets.UTF_8).length, body.length());

        assertNull(result.error());
        assertEquals(SOURCE, result.sourceUrl());
        assertEquals(body, result.body());
        assertFalse(result.truncated());
    }

    @Test
    void identicalPrefixesExposeWhichLimitWasHitWithoutAddingPresentationText() throws IOException {
        var complete = extract("sample", 6, 6);
        var bytes = extract("sample!", 6, 7);
        var chars = extract("sample!", 7, 6);

        assertEquals("sample", complete.body());
        assertFalse(complete.truncated());
        assertEquals(complete.body(), bytes.body());
        assertTrue(bytes.byteTruncated());
        assertTrue(bytes.truncated());
        assertEquals(complete.body(), chars.body());
        assertFalse(chars.byteTruncated());
        assertTrue(chars.truncated());
        assertTrue(chars.text().endsWith("sample\n... [内容已截断，共 7 字符]"));
    }

    @Test
    void filteredEmptyBodyHasNoPlaceholderAndCharacterLimitPreservesUnicode() throws IOException {
        var empty = extract("<script>hidden</script>", 100, 10);
        assertEquals("", empty.body());
        assertFalse(empty.truncated());
        assertTrue(empty.text().endsWith("（页面无文本内容）"));
        var clipped = extract("a🌎z", 100, 2);
        assertEquals("a", clipped.body());
        assertTrue(clipped.truncated());
    }

    @Test
    void disabledFetchReturnsOnlyAnErrorBeforeResolution() {
        var config = mock(AgenticConfigService.class);
        when(config.getBoolean("ai.web.enabled", true)).thenReturn(false);
        var resolver = mock(WebFetchTool.HostResolver.class);
        var tool = new WebFetchTool(config, resolver);
        try {
            var result = tool.fetch(SOURCE);
            assertFalse(result.succeeded());
            assertEquals(WebFetchResult.Code.WEB_FETCH_DISABLED, result.error().code());
            assertNull(result.body());
            assertFalse(result.truncated());
            verifyNoInteractions(resolver);
        } finally {
            tool.shutdown();
        }
    }
}
