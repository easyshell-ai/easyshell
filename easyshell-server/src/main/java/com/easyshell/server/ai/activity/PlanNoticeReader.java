package com.easyshell.server.ai.activity;

import com.easyshell.server.common.time.StorageTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

/** Operational delivery state only. The personal inbox, recipient and channel are outside this domain. */
@Component
final class PlanNoticeReader extends MonitorReader {
    static final String DOMAIN = "OPS_NOTICE";
    static final String PREFIX = "ops_notice";
    private static final Set<String> STATES = Set.of("PENDING", "SENDING", "UNKNOWN", "DELIVERED", "FAILED", "SKIPPED");
    private static final Set<String> TYPES = Set.of("APPROVAL", "QUESTION", "FAILED", "UNKNOWN", "COMPLETED");
    // AiOpsNotifications writes UTC DATETIME, whereas JdbcSiteReader compares storage-local timestamps.
    private static final String CREATED = "TIMESTAMPADD(SECOND," + StorageTime.OFFSET.getTotalSeconds() + ",n.created_at)";

    PlanNoticeReader(JdbcTemplate jdbc) {
        super(jdbc, DOMAIN, PREFIX, """
                ai_ops_notice n JOIN ai_ops_incident i ON i.id=n.incident_id AND i.actor_id=n.user_id
                """, "n.id", CREATED, "n.incident_id,n.notice_type,n.state,n.claimed_at,i.plan_id,i.probe_id,i.generation");
    }

    @Override protected Map<String, String> filters() {
        return Map.of("planId", "i.plan_id", "probeId", "i.probe_id", "status", "n.state");
    }

    @Override protected String hostCondition(boolean generation) {
        return host("i.agent_id", "i.generation", generation);
    }

    @Override protected Set<String> statuses() { return STATES; }

    @Override protected void project(ResultSet row, Map<String, Object> item, boolean detail) throws SQLException {
        String type = code(row.getString("notice_type"), TYPES);
        item.put("title", type + " · Notice #" + row.getLong("site_id"));
        item.put("status", code(row.getString("state"), STATES));
        item.put("noticeType", type);
        item.put("planId", row.getLong("plan_id"));
        item.put("probeId", row.getLong("probe_id"));
        item.put("generation", row.getObject("generation", Long.class));
        item.put("incidentRef", "ops:" + row.getLong("incident_id"));
        if (detail) {
            var claimed = row.getObject("claimed_at", LocalDateTime.class);
            item.put("claimedAt", claimed == null ? null : claimed.toInstant(ZoneOffset.UTC).toString());
            if ("DELIVERED".equals(item.get("status"))) {
                new Detail(item).missing("deliveredAt", "DELIVERY_TIME_NOT_RECORDED");
            }
        }
    }
}
