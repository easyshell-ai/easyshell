package com.easyshell.server.ai.service;

import java.util.*;
import java.util.function.BinaryOperator;
import java.util.function.Function;

/** A session has at most one parent. Broken links start trees; a cycle shares one reachable subtree. */
final class ChatSessionGraph {
    private final Map<String, String> parents;
    private final Map<String, List<String>> children = new HashMap<>();

    ChatSessionGraph(Map<String, String> parents) {
        this.parents = parents;
        parents.forEach((id, parent) -> {
            if (parent != null && parents.containsKey(parent)) {
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(id);
            }
        });
    }

    /**
     * Visit each session once in depth-first order (so every subtree is contiguous), then
     * combine immutable summaries bottom-up. Avoid recursion even for corrupt, deep history.
     */
    <T> Map<String, T> rollUp(Function<String, T> own, BinaryOperator<T> combine) {
        Map<String, T> totals = new HashMap<>();
        List<String> order = new ArrayList<>();
        ArrayDeque<String> stack = new ArrayDeque<>();
        parents.forEach((id, parent) -> {
            if (parent == null || !parents.containsKey(parent)) stack.push(id);
        });
        drain(stack, order, null);
        merge(order, own, combine, totals);
        if (totals.size() == parents.size()) return totals;

        // Each remaining component has one cycle. Start on it, skip the edge back to the
        // start, and give every cycle member the combined value, including attached trees.
        for (String id : parents.keySet()) {
            if (totals.containsKey(id)) continue;
            Set<String> path = new HashSet<>();
            String start = id;
            while (path.add(start)) start = parents.get(start);
            order.clear();
            stack.push(start);
            drain(stack, order, start);
            merge(order, own, combine, totals);
            for (String member = parents.get(start); !member.equals(start); member = parents.get(member)) {
                totals.put(member, totals.get(start));
            }
        }
        return totals;
    }

    private void drain(ArrayDeque<String> stack, List<String> order, String cycleStart) {
        while (!stack.isEmpty()) {
            String id = stack.pop();
            order.add(id);
            for (String child : children.getOrDefault(id, List.of())) {
                if (!child.equals(cycleStart)) stack.push(child);
            }
        }
    }

    private <T> void merge(List<String> order, Function<String, T> own, BinaryOperator<T> combine,
                           Map<String, T> totals) {
        for (int i = order.size() - 1; i >= 0; i--) {
            String id = order.get(i);
            T total = own.apply(id);
            for (String child : children.getOrDefault(id, List.of())) {
                T subtree = totals.get(child);
                if (subtree != null) total = combine.apply(total, subtree);
            }
            totals.put(id, total);
        }
    }

    /** Only oversized work trees need the historical breadth-first cut, including the root. */
    List<String> first(String root, int limit) {
        List<String> ids = new ArrayList<>(limit);
        ids.add(root);
        for (int i = 0; i < ids.size() && ids.size() < limit; i++) {
            for (String child : children.getOrDefault(ids.get(i), List.of())) {
                // With a single parent the only possible repeat is the starting session.
                if (!child.equals(root)) ids.add(child);
                if (ids.size() == limit) break;
            }
        }
        return ids;
    }
}
