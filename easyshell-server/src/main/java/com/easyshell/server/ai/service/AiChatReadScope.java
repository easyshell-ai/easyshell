package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import org.springframework.data.domain.PageRequest;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** The explicitly readable root and only the actor's active descendants, including the root in the cap. */
record AiChatReadScope(String root, Long userId, Set<String> ids) {
    static final int MAX_SESSIONS = 1000;

    @FunctionalInterface
    interface Children {
        List<String> find(Long userId, List<String> parents, Set<String> seen, PageRequest limit);
    }

    static AiChatReadScope tree(String root, Long userId, Children children, String overflow) {
        var seen = new LinkedHashSet<String>();
        seen.add(root);
        List<String> parents = List.of(root);
        while (!parents.isEmpty()) {
            int remaining = MAX_SESSIONS - seen.size();
            // Exclude visited ids before limiting so a cycle cannot hide an overflow.
            var next = children.find(userId, parents, seen, PageRequest.of(0, remaining + 1));
            if (next.size() > remaining) throw new BusinessException(400, overflow);
            parents = next.stream().filter(seen::add).toList();
        }
        return new AiChatReadScope(root, userId, Set.copyOf(seen));
    }
}
