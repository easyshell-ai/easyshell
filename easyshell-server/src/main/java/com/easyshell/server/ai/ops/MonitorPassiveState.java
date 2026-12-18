package com.easyshell.server.ai.ops;

import com.easyshell.server.ai.ops.AiOpsModels.Evidence.Member;
import com.easyshell.server.ai.ops.AiOpsModels.Evidence.Passive;
import com.easyshell.server.monitor.service.MonitorPassiveMembership;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.easyshell.server.ai.ops.AiOpsIncidents.breach;

/** Bounded, trigger-local checkpoint. Missing windows clear streaks but retain sample high-water marks. */
record MonitorPassiveState(String scope, int expected, Map<String, Cursor> members) {
    record Cursor(long generation, String sampleId, LocalDateTime sampledAt, int hits, long run) {
        Cursor reset() {
            return hits == 0 ? this : new Cursor(generation, sampleId, sampledAt, 0, run);
        }
    }
    record Decision(int hits, boolean clear, double value, Passive proof, List<Member> covered) {
        static final Decision MISSING = new Decision(0, false, 0, null, List.of());
    }

    static MonitorPassiveState empty(MonitorPassiveMembership live) {
        return new MonitorPassiveState(live.scope(), live.expected(), new HashMap<>());
    }

    boolean current(MonitorPassiveMembership live) {
        return expected == live.expected() && Objects.equals(scope, live.scope())
                && members.entrySet().stream().allMatch(e -> Objects.equals(
                        live.generations().get(e.getKey()), e.getValue().generation()));
    }

    boolean known(Member member) {
        var previous = members.get(member.agentId());
        return previous != null && previous.generation() == member.generation();
    }

    boolean counted(Member member, long run) {
        var cursor = members.get(member.agentId());
        return cursor != null && cursor.run() == run && cursor.generation() == member.generation()
                && cursor.sampleId().equals(member.sampleId()) && cursor.sampledAt().equals(member.sampledAt());
    }

    void reset() {
        members.replaceAll((agent, cursor) -> cursor.reset());
    }

    Decision advance(MonitorPassiveWindow window, long run, String comparator, double threshold, double recovery,
                     int consecutive, int priorHits, boolean firing) {
        if (window == null) {
            reset();
            return Decision.MISSING;
        }
        String aggregation = window.contract().aggregation();
        boolean any = "ANY".equals(aggregation);
        var fresh = new ArrayList<Member>();
        var qualified = new ArrayList<Member>();
        var extended = new HashSet<String>();
        int hits = 0;
        for (var member : window.members()) {
            Cursor last = members.get(member.agentId());
            if (last != null && (last.sampleId().equals(member.sampleId())
                    || !member.sampledAt().isAfter(last.sampledAt()))) continue;
            fresh.add(member);
            int streak = 0;
            if (any && breach(comparator, member.value(), threshold)) {
                extended.add(member.agentId());
                streak = last == null ? 1 : Math.min(consecutive - 1, last.hits()) + 1;
                if (streak >= consecutive || firing) qualified.add(member);
                hits = Math.max(hits, streak);
            }
            members.put(member.agentId(), new Cursor(member.generation(), member.sampleId(), member.sampledAt(), streak, run));
        }
        if (any && fresh.size() < expected) {
            // Only this window's own observations can extend a streak. Preserve other members' dedup fences.
            members.replaceAll((agent, cursor) -> extended.contains(agent) ? cursor : cursor.reset());
        }
        if (fresh.isEmpty() || !any && fresh.size() != expected) return Decision.MISSING;
        List<Member> selected = qualified.isEmpty() ? fresh : qualified;
        double value = MonitorPassiveWindow.value(aggregation, comparator, selected);
        if (!any) hits = breach(comparator, value, threshold) ? Math.min(consecutive - 1, priorHits) + 1 : 0;
        boolean clear = firing && hits == 0 && fresh.size() == expected && (any
                ? fresh.stream().noneMatch(m -> breach(comparator, m.value(), recovery))
                : !breach(comparator, value, recovery));
        // Non-qualifying members are retained only in memory to calculate coverage after destination fences.
        return new Decision(hits, clear, value, window.evidence(fresh.size(), selected), fresh);
    }
}
