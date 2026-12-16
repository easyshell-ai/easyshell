package com.easyshell.server.ai.activity;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A registered domain owns its read model. Reject unsupported filters, filter before counting,
 * and return only shared fields. A position is the last emitted (event time, stable id) pair.
 * Totals describe the full query, irrespective of the position. Missing metrics have null
 * values and an explicit reason; an empty result is not a substitute for unavailable evidence.
 */
public interface SiteRecordReader {
    String domain();
    String prefix();
    default Domain description() {
        return new Domain(domain(), prefix(), List.of("STARTED_IN_PERIOD"), List.of(), List.of());
    }

    record Domain(String domain, String prefix, List<String> bases, List<String> filters, List<String> statuses) {}
    Page search(SiteReadContext context, SiteQuery query, SiteQuery.Window window, Position after);
    Map<String, Object> read(SiteReadContext context, String id);

    /**
     * Revalidate at most SiteRecords.LABEL_BATCH_SIZE distinct local IDs in one bounded lookup.
     * Return local ID -> shared display title only for records currently readable by this viewer.
     * Omit invalid, missing and restricted IDs. No detail reads or continuation resolution.
     */
    default Map<String, String> visibleTitles(SiteReadContext context, Set<String> ids) {
        return Map.of();
    }

    /** Fields whose withdrawal or revision must invalidate a previously supplied model reference. */
    default Map<String, Map<String, Object>> summaries(SiteReadContext context, Set<String> ids) {
        return Map.of();
    }

    /** An exact identifier can outlive the asset; a display name must resolve to a single generation. */
    default List<Host> resolveHost(SiteReadContext context, SiteQuery query) {
        return List.of(new Host(query.host(), query.generation()));
    }

    record Host(String id, Long generation) {}
    record Position(Instant time, String id) {}
    record Page(Map<String, Long> counts, List<Map<String, Object>> items, Position next,
                Map<String, String> missing) {}
}
