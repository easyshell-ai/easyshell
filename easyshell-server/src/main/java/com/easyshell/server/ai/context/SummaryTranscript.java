package com.easyshell.server.ai.context;

import com.easyshell.server.ai.model.entity.AiChatMessage;
import com.easyshell.server.ai.security.SensitiveDataFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class SummaryTranscript {
    private SummaryTranscript() { }

    static List<String> exchanges(List<AiChatMessage> rows, SensitiveDataFilter filter, int messageChars) {
        List<String> blocks = new ArrayList<>();
        StringBuilder block = new StringBuilder();
        for (AiChatMessage row : rows) {
            String role = row.getRole();
            if ("user".equals(role) && !block.isEmpty()) {
                blocks.add(block.toString());
                block.setLength(0);
            }
            block.append('[').append(role == null ? "UNKNOWN" : role.toUpperCase(Locale.ROOT))
                    .append(" #").append(row.getId());
            if (row.getToolName() != null) block.append(" tool=").append(row.getToolName());
            block.append("]\n");

            String content = row.getContent();
            String filtered = filter.filter(content == null ? "" : content);
            appendFragments(block, filtered, Math.max(1, messageChars));
            block.append('\n');
        }
        if (!block.isEmpty()) blocks.add(block.toString());
        return List.copyOf(blocks);
    }

    // Keep fragments adjacent so formatting never inserts text into a command or identifier.
    private static void appendFragments(StringBuilder block, String text, int target) {
        int start = 0;
        while (text.length() - start > target) {
            int end = start + target;
            if (Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) end++;
            block.append(text, start, end);
            start = end;
        }
        block.append(text, start, text.length());
    }
}
