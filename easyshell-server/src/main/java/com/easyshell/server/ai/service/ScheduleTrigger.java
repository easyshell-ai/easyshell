package com.easyshell.server.ai.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/** The caller of an immediate run is distinct from the schedule's execution account. */
public record ScheduleTrigger(Kind kind, Long requestedBy) {
    public enum Kind { TIMER, MANUAL_RUN }
    public static final ScheduleTrigger TIMER = new ScheduleTrigger(Kind.TIMER, null);

    public ScheduleTrigger {
        if (kind == null || (kind == Kind.TIMER ? requestedBy != null : requestedBy == null || requestedBy <= 0)) {
            throw new IllegalArgumentException("Invalid schedule trigger");
        }
    }

    public static ScheduleTrigger manual(Long actor) {
        return new ScheduleTrigger(Kind.MANUAL_RUN, actor);
    }

    boolean manual() {
        return kind == Kind.MANUAL_RUN;
    }

    /** Both columns are absent for an old definition. Partial or conflicting evidence is never upgraded. */
    static boolean matches(ResultSet row, ScheduleTrigger frozen) throws SQLException {
        String kind = row.getString("trigger_kind");
        Long actor = row.getObject("requested_by", Long.class);
        return frozen == null ? kind == null && actor == null
                : frozen.kind.name().equals(kind) && Objects.equals(frozen.requestedBy, actor);
    }
}
