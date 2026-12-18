package com.easyshell.server.ai.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/** Request-local counts. No message bodies, run snapshots or individual events cross JDBC. */
final class ChatWorkCounts {
    private static final int BATCH = 1000;
    private static final int TREE_LIMIT = ChatWorkStateService.MAX_DESCENDANT_SESSIONS + 1;
    private final JdbcTemplate jdbc;
    private final Long userId;
    private final Map<String, Counts> own = new HashMap<>();
    private final Map<String, Counts> totals = new HashMap<>();

    record Counts(int unread, int failed, int active) {
        static final Counts ZERO = new Counts(0, 0, 0);

        Counts plus(Counts other) {
            return new Counts(unread + other.unread, failed + other.failed, active + other.active);
        }
    }

    private record Subtree(int size, Counts counts, int firstMissing, int lastMissing) {
        Subtree plus(Subtree other) {
            return new Subtree(size + other.size, counts.plus(other.counts),
                    Math.min(firstMissing, other.firstMissing), Math.max(lastMissing, other.lastMissing));
        }
    }

    ChatWorkCounts(JdbcTemplate jdbc, Long userId, Map<String, String> parents, Set<String> states) {
        this.jdbc = jdbc;
        this.userId = userId;
        var ids = new ArrayList<>(states);
        for (int start = 0; start < ids.size(); start += BATCH) {
            var batch = ids.subList(start, Math.min(start + BATCH, ids.size()));
            String filter = "w.session_id IN (" + String.join(",", Collections.nCopies(batch.size(), "?")) + ") AND";
            aggregate(own, "", "s.id", filter, batch);
        }

        // Stateful descendants always use their own watermarks, so their totals can be
        // shared. A stateless descendant instead inherits *each* root's two watermarks,
        // even across an intermediate state. DFS gives these descendants one interval.
        // When the cap can apply, use sibling ID order (the owner/parent index order).
        // Viewing a child changes the list order but must not move it inside the cut.
        var graph = new ChatSessionGraph(parents.size() > TREE_LIMIT ? new TreeMap<>(parents) : parents);
        Map<String, Integer> positions = new LinkedHashMap<>();
        var subtrees = graph.rollUp(id -> {
            if (states.contains(id)) return new Subtree(1, own(id), Integer.MAX_VALUE, -1);
            int index = positions.size();
            positions.put(id, index);
            return new Subtree(1, Counts.ZERO, index, index);
        }, Subtree::plus);
        var inherited = new Inherited(new ArrayList<>(positions.keySet()));
        for (String root : states) {
            var tree = subtrees.get(root);
            if (tree.size <= TREE_LIMIT) {
                totals.put(root, tree.counts);
                inherited.add(root, tree.firstMissing, tree.lastMissing);
            } else {
                clip(root, graph.first(root, TREE_LIMIT), positions, inherited);
            }
        }
        inherited.flush();
    }

    Counts own(String id) { return own.getOrDefault(id, Counts.ZERO); }
    Counts total(String id) { return totals.get(id); }

    private void clip(String root, List<String> ids, Map<String, Integer> positions, Inherited inherited) {
        int unread = 0, failed = 0, active = 0;
        List<Integer> selected = new ArrayList<>();
        for (String id : ids) {
            Counts counts = own(id);
            unread += counts.unread;
            failed += counts.failed;
            active += counts.active;
            // Cycle members share subtree boundaries but have distinct positions.
            Integer position = positions.get(id);
            if (position != null) selected.add(position);
        }
        totals.put(root, new Counts(unread, failed, active));
        selected.sort(null);
        for (int i = 0; i < selected.size(); i++) {
            int first = selected.get(i);
            while (i + 1 < selected.size() && selected.get(i + 1) == selected.get(i) + 1) i++;
            inherited.add(root, first, selected.get(i));
        }
    }

    /**
     * One read per batch. Group the two event sources independently to avoid multiplying rows.
     * Use the topology's session ID as the map key even when the work row matches by collation.
     * Comparing stored TIMESTAMP(6) columns preserves the session clock.
     */
    private void aggregate(Map<String, Counts> counts, String scope, String target, String filter,
                           List<String> parameters) {
        List<Object> args = new ArrayList<>(parameters);
        args.add(userId);
        jdbc.query("""
                WITH targets AS (
                    SELECT s.id AS root_id, %s AS target_id, w.last_viewed_message_id, w.viewed_at
                    FROM ai_chat_work_state w
                    JOIN ai_chat_session s ON s.id=w.session_id
                    %s
                    WHERE %s w.user_id=?
                )
                SELECT t.root_id, COUNT(*), 0, 0
                FROM targets t JOIN ai_chat_message m ON m.session_id=t.target_id
                WHERE m.id>COALESCE(t.last_viewed_message_id,0) AND m.role IN ('user','assistant')
                GROUP BY t.root_id
                UNION ALL
                SELECT t.root_id, 0, COUNT(CASE WHEN r.finished=TRUE THEN 1 END),
                       COUNT(CASE WHEN r.finished=FALSE THEN 1 END)
                FROM targets t JOIN ai_chat_run_snapshot r ON r.session_id=t.target_id
                WHERE r.finished=FALSE OR (r.finished=TRUE AND r.status IN ('FAILED','INTERRUPTED')
                                           AND r.created_at>t.viewed_at)
                GROUP BY t.root_id
                """.formatted(target, scope, filter), rs -> {
            counts.merge(rs.getString(1), new Counts(rs.getInt(2), rs.getInt(3), rs.getInt(4)), Counts::plus);
        }, args.toArray());
    }

    private record Range(String root, int first, int last) {}

    /** Bound both sides of the interval join, without materializing root x descendant pairs. */
    private final class Inherited {
        private final List<String> missing;
        private final Map<Integer, List<Range>> pages = new HashMap<>();

        Inherited(List<String> missing) { this.missing = missing; }

        void add(String root, int first, int last) {
            while (first <= last) {
                int page = first / BATCH;
                int end = Math.min(last, (page + 1) * BATCH - 1);
                var ranges = pages.computeIfAbsent(page, ignored -> new ArrayList<>());
                ranges.add(new Range(root, first, end));
                if (ranges.size() == BATCH) query(ranges);
                first = end + 1;
            }
        }

        void flush() { pages.values().forEach(this::query); }

        private void query(List<Range> ranges) {
            if (ranges.isEmpty()) return;
            List<String> args = new ArrayList<>();
            StringJoiner roots = new StringJoiner(",");
            int first = Integer.MAX_VALUE, last = -1;
            for (var range : ranges) {
                roots.add("ROW(?," + range.first + "," + range.last + ")");
                args.add(range.root);
                first = Math.min(first, range.first);
                last = Math.max(last, range.last);
            }
            StringJoiner children = new StringJoiner(",");
            for (int i = first; i <= last; i++) {
                children.add("ROW(?," + i + ")");
                args.add(missing.get(i));
            }
            // Anchor the derived IDs to the stored column collation, which can differ
            // from the MySQL connection's default on upgraded installations.
            String scope = """
                    JOIN (SELECT session_id AS id, 0 AS lo, 0 AS hi FROM ai_chat_work_state WHERE FALSE
                          UNION ALL VALUES %s) AS roots ON roots.id=w.session_id
                    JOIN (SELECT id, 0 AS pos FROM ai_chat_session WHERE FALSE
                          UNION ALL VALUES %s) AS children ON children.pos BETWEEN roots.lo AND roots.hi
                    """.formatted(roots, children);
            aggregate(totals, scope, "children.id", "", args);
            ranges.clear();
        }
    }
}
