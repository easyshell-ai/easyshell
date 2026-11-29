package com.easyshell.server.ai.usage;

import com.easyshell.server.common.exception.BusinessException;
import java.time.Duration;
import java.time.Instant;

public record ActualUsageQuery(Instant from, Instant to, GroupBy groupBy,
                               String model, String agentId, String sessionId, int page, int size,
                               boolean includeDescendants) {
    public enum GroupBy { DAY, MODEL, AGENT, SESSION }

    /** Existing callers without descendant aggregation keep own-session semantics. */
    public ActualUsageQuery(Instant from, Instant to, GroupBy groupBy,
                            String model, String agentId, String sessionId, int page, int size) {
        this(from, to, groupBy, model, agentId, sessionId, page, size, false);
    }

    public ActualUsageQuery {
        if (from == null || to == null || !from.isBefore(to)
                || Duration.between(from, to).compareTo(Duration.ofDays(31)) > 0)
            throw new BusinessException(400, "USAGE_RANGE_MUST_BE_WITHIN_31_DAYS");
        if (groupBy == null || page < 0 || size < 1 || size > 100 || page > 10000)
            throw new BusinessException(400, "USAGE_INVALID_PAGINATION_OR_GROUP");
        for (String value : new String[]{model, agentId, sessionId})
            if (value != null && (value.isBlank() || value.length() > 256))
                throw new BusinessException(400, "USAGE_INVALID_FILTER");
    }
}
