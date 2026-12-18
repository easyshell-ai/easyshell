package com.easyshell.server.ai.ops;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/** Facts supplied by the enqueueing service, independent of the executing worker and session key. */
public record OpsStartOrigin(Kind kind, Long requestedBy, Long wakeVersion) {
    public enum Kind { AUTO_CONFIGURE, MANUAL_RUN, INCIDENT, UNKNOWN }

    static OpsStartOrigin automatic(AiOpsStore.PlanRow plan) {
        return new OpsStartOrigin(Kind.AUTO_CONFIGURE, plan.actorId(), plan.wakeVersion());
    }

    static OpsStartOrigin manual(long actor) {
        return new OpsStartOrigin(Kind.MANUAL_RUN, actor, null);
    }

    static OpsStartOrigin incident() {
        return new OpsStartOrigin(Kind.INCIDENT, null, null);
    }

    public static OpsStartOrigin read(ResultSet row, String wakeColumn) throws SQLException {
        String value = row.getString("trigger_kind");
        Kind kind;
        try {
            kind = value == null ? Kind.UNKNOWN : Kind.valueOf(value);
        } catch (IllegalArgumentException unsupported) {
            kind = Kind.UNKNOWN;
        }
        return new OpsStartOrigin(kind, row.getObject("requested_by", Long.class), row.getObject(wakeColumn, Long.class));
    }

    public boolean validFor(long actor, Long incidentId) {
        if (incidentId != null) return kind == Kind.INCIDENT && requestedBy == null && wakeVersion == null;
        if (!Objects.equals(requestedBy, actor)) return false;
        return kind == Kind.MANUAL_RUN && wakeVersion == null
                || kind == Kind.AUTO_CONFIGURE && wakeVersion != null && wakeVersion > 0;
    }

    boolean configurationAllowed(AiOpsStore.PlanRow plan) {
        return validFor(plan.actorId(), null) && (kind == Kind.MANUAL_RUN
                || plan.wakeEnabled() && wakeVersion == plan.wakeVersion());
    }
}
