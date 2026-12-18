package com.easyshell.server.service;

import com.easyshell.server.repository.TargetMember;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** Expand one read of the requested parents. Execution-time checks must take their own snapshots. */
public final class TargetExpansion {
    private static final int PARENT_BATCH = 500;

    private TargetExpansion() {}

    public static List<String> expand(List<Long> parentIds, Function<List<Long>, List<TargetMember>> read) {
        var parents = parentIds.stream().filter(Objects::nonNull).distinct().toList();
        var agents = new LinkedHashSet<String>();
        for (int start = 0; start < parents.size(); start += PARENT_BATCH) {
            var batch = parents.subList(start, Math.min(start + PARENT_BATCH, parents.size()));
            var byParent = new HashMap<Long, List<String>>();
            for (var member : read.apply(batch)) {
                byParent.computeIfAbsent(member.parentId(), id -> new ArrayList<>()).add(member.agentId());
            }
            // SQL orders members within each parent, but the caller determines parent precedence.
            for (var parent : batch) agents.addAll(byParent.getOrDefault(parent, List.of()));
        }
        return new ArrayList<>(agents);
    }
}
