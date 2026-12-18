package com.easyshell.server.ai.action;

import com.easyshell.server.ai.ops.AiOpsModels.PlanInput;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.hostsecurity.entity.HostSecurityScan;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.hutool.crypto.digest.DigestUtil.sha256Hex;
import static com.easyshell.server.ai.action.BusinessDrafts.*;
import static com.easyshell.server.ai.action.DraftInputs.decode;
import static com.easyshell.server.ai.action.DraftInputs.encode;

/** Admission facts for the original conversation. Never follow a later configuration or scan attempt. */
public final class DraftReceipts {
    private DraftReceipts() {}

    private static final SensitiveDataFilter FILTER = new SensitiveDataFilter();
    private static final Pattern USER_INFO = Pattern.compile("://[^/\\s?#]*@");

    public static void plan(JdbcTemplate jdbc, long actor, String draftId, long version, String digest,
                            long id, long submittedVersion, PlanInput input, String configuration) {
        String json = planJson(id, submittedVersion, input, configuration);
        append(jdbc, actor, draftId, version, PLAN, id, digest, json, configuration != null);
        // The create transaction already owns the completed submission. Seal the exact redacted projection once.
        var record = accepted(jdbc, draftId, actor);
        if (record == null || !json.equals(record.acceptance().json()) || jdbc.update("""
                UPDATE ai_ops_plan_submission SET receipt_digest=?
                WHERE actor_id=? AND plan_id=? AND key_digest=? AND request_digest=? AND submitted_version=?
                  AND receipt_digest IS NULL AND ((configuration_session_id IS NULL AND ? IS NULL)
                    OR CAST(configuration_session_id AS BINARY(256))=CAST(? AS BINARY(256)))
                """, record.acceptance().proof(), actor, id, sha256Hex(draftId), digest, submittedVersion,
                configuration, configuration) != 1) throw conflict();
    }

    public static void scan(JdbcTemplate jdbc, String draftId, long version, HostSecurityScan scan) {
        append(jdbc, scan.getActorUserId(), draftId, version, SCAN, scan.getId(), scan.getRequestDigest(),
                scanJson(scan.getId(), scan.getAiSessionId(), decode(scan.getRequestSnapshotJson(), ScanInput.class)), true);
    }

    private static void append(JdbcTemplate jdbc, long actor, String draftId, long version, String step,
                               long id, String digest, String json, boolean watch) {
        if (draftId == null || draftId.length() != 36) throw conflict();
        if (jdbc.update("""
                INSERT INTO ai_chat_draft_receipt(draft_id,actor_id,session_id,turn_id,producer_run_id,
                    assistant_message_id,step_key,draft_version,business_id,business_digest,receipt_json,watch_at)
                SELECT draft_id,actor_id,session_id,turn_id,run_id,assistant_message_id,step_key,version,
                    business_id,business_digest,?,CASE WHEN ? THEN CURRENT_TIMESTAMP(6) END FROM ai_chat_business_draft
                WHERE draft_id=? AND actor_id=? AND version=? AND business_id=? AND stale_targets=FALSE AND cancelled_at IS NULL
                  AND assistant_message_id IS NOT NULL AND CAST(draft_id AS BINARY(144))=CAST(? AS BINARY(144))
                  AND CAST(step_key AS BINARY(96))=CAST(? AS BINARY(96))
                  AND CAST(business_digest AS BINARY(64))=CAST(? AS BINARY(64))
                """, json, watch, draftId, actor, version, id, draftId, step, digest) != 1) throw conflict();
    }

    private record PlanReceipt(String type, String status, long planId, long submittedVersion,
                               String configurationSessionId, String planStatus, String name, String objective,
                               String targetType, List<String> targetIds, List<Long> probeIds, List<String> networkTargets,
                               boolean enabled, boolean autoConfigure, boolean notifyCompleted,
                               String provider, String model, String reasoningEffort) {}

    private static String planJson(long id, long version, PlanInput input, String configuration) {
        if (input.enabled() == null || input.autoConfigure() == null || input.notifyCompleted() == null
                || input.targetIds() == null || input.networkTargets() == null || input.probeIds() == null) throw conflict();
        String status = !input.enabled() ? "DISABLED" : configuration == null ? "READY" : "PENDING";
        return encode(new PlanReceipt(PLAN, "ACCEPTED", id, version, configuration, status,
                safe(input.name()), safe(input.objective()), input.targetType(), input.targetIds(), input.probeIds(),
                input.networkTargets().stream().map(DraftReceipts::endpoint).toList(), input.enabled(), input.autoConfigure(),
                input.notifyCompleted(), safe(input.provider()), safe(input.model()), input.reasoningEffort()));
    }

    @JsonIgnoreProperties({"schemaVersion", "agentKey"})
    private record ScanInput(String objective, String scope, List<String> targetAgentIds,
                             String provider, String model, String reasoningEffort) {}

    private record ScanReceipt(String type, String status, long scanId, String aiSessionId, String scanStatus,
                               String objective, String scope, List<String> targetAgentIds,
                               String provider, String model, String reasoningEffort) {}

    private static String scanJson(long id, String session, ScanInput input) {
        if (input.targetAgentIds() == null || input.targetAgentIds().isEmpty()) throw conflict();
        return encode(new ScanReceipt(SCAN, "ACCEPTED", id, session, "PENDING", safe(input.objective()),
                safe(input.scope()), input.targetAgentIds(), safe(input.provider()), safe(input.model()), input.reasoningEffort()));
    }

    private static String safe(String value) {
        return value != null && USER_INFO.matcher(value).find() ? "***" : FILTER.filter(value);
    }

    // URL queries may carry private access parameters even on otherwise public targets.
    private static String endpoint(String value) {
        int query = value.indexOf('?');
        return safe(query < 0 ? value : value.substring(0, query) + "?***");
    }

    private record Accepted(String draft, long actor, String session, String turn, String producer, long assistant,
                            long version, String type, long id, String digest, String json, String fields, String targets) {
        String proof() { return sha256Hex(encode(this)); }
    }

    /** Delivery metadata is mutable and never part of the immutable acceptance digest. */
    public record Verified(String session, String provider, String model, String state, String run, String decision,
                           String digest, String json) {
        static Verified read(java.sql.ResultSet rs, String decision) throws java.sql.SQLException {
            return new Verified(rs.getString("session_id"), rs.getString("chat_provider"), rs.getString("chat_model"),
                    rs.getString("state"), rs.getString("run_id"), decision, rs.getString("business_digest"),
                    rs.getString("receipt_json"));
        }
    }

    private record Stored(Accepted acceptance, Verified delivery) {}

    /** The caller separately verifies the original human turn, publication and current conversation branch. */
    static Verified verified(JdbcTemplate jdbc, String draftId, long actor) {
        if (draftId == null || draftId.length() != 36 || actor <= 0) return null;
        try {
            var stored = accepted(jdbc, draftId, actor);
            if (stored == null) return null;
            var receipt = stored.acceptance();
            var targets = decode(receipt.targets(), DraftTargets.Snapshot.class);
            if (targets.generations() == null || targets.generations().size() > 50 || targets.revisions() == null) return null;
            boolean current = switch (receipt.type()) {
                case PLAN -> currentPlan(jdbc, receipt, targets);
                case SCAN -> currentScan(jdbc, receipt, targets);
                default -> false;
            };
            return current ? stored.delivery() : null;
        } catch (BusinessException | IllegalArgumentException malformed) {
            return null;
        }
    }

    private static Stored accepted(JdbcTemplate jdbc, String draftId, long actor) {
        var receipts = jdbc.query("""
                    SELECT r.session_id,r.turn_id,r.producer_run_id,r.assistant_message_id,r.draft_version,
                           r.step_key,r.business_id,r.business_digest,r.receipt_json,d.fields_json,d.targets_json,
                           d.chat_provider,d.chat_model,r.state,r.run_id
                    FROM ai_chat_draft_receipt r JOIN ai_chat_business_draft d ON d.draft_id=r.draft_id
                    JOIN sys_user u ON u.id=d.actor_id AND u.status=1
                    WHERE r.draft_id=? AND r.actor_id=? AND d.actor_id=r.actor_id AND d.stale_targets=FALSE
                      AND d.version=r.draft_version AND d.business_id=r.business_id AND d.cancelled_at IS NULL
                      AND d.assistant_message_id=r.assistant_message_id
                      AND CAST(d.session_id AS BINARY(256))=CAST(r.session_id AS BINARY(256))
                      AND CAST(d.turn_id AS BINARY(256))=CAST(r.turn_id AS BINARY(256))
                      AND CAST(d.run_id AS BINARY(256))=CAST(r.producer_run_id AS BINARY(256))
                      AND CAST(r.draft_id AS BINARY(144))=CAST(? AS BINARY(144))
                      AND CAST(d.draft_id AS BINARY(144))=CAST(r.draft_id AS BINARY(144))
                      AND CAST(d.step_key AS BINARY(96))=CAST(r.step_key AS BINARY(96))
                      AND CAST(d.business_digest AS BINARY(64))=CAST(r.business_digest AS BINARY(64))
                    """, (rs, n) -> {
            var delivery = Verified.read(rs, "ACCEPTED");
            var acceptance = new Accepted(draftId, actor, delivery.session(), rs.getString("turn_id"),
                    rs.getString("producer_run_id"), rs.getLong("assistant_message_id"), rs.getLong("draft_version"),
                    rs.getString("step_key"), rs.getLong("business_id"), delivery.digest(), delivery.json(),
                    rs.getString("fields_json"), rs.getString("targets_json"));
            return new Stored(acceptance, delivery);
        }, draftId, actor, draftId);
        return receipts.size() == 1 ? receipts.get(0) : null;
    }

    private static boolean currentPlan(JdbcTemplate jdbc, Accepted receipt, DraftTargets.Snapshot targets) {
        // Even a same-version title edit can replace the definition. Only the submission proves what was accepted.
        var plans = jdbc.query("""
                SELECT u.key_digest,u.request_digest,u.submitted_version,u.configuration_session_id,u.receipt_digest,p.version
                FROM ai_ops_plan_submission u JOIN ai_ops_plan p ON p.id=u.plan_id AND p.actor_id=u.actor_id
                WHERE u.plan_id=? AND u.actor_id=? AND p.deleted=FALSE AND p.version>=u.submitted_version
                  AND (u.configuration_session_id IS NULL OR EXISTS (
                    SELECT 1 FROM ai_ops_start s JOIN ai_chat_session c ON c.id=s.session_id AND c.user_id=s.actor_id
                    WHERE s.plan_id=p.id AND s.actor_id=p.actor_id AND s.plan_version=u.submitted_version
                      AND CAST(s.trigger_kind AS BINARY(96))=CAST('AUTO_CONFIGURE' AS BINARY(96))
                      AND s.requested_by=p.actor_id AND s.incident_id IS NULL
                      AND s.wake_version>0
                      AND s.session_id=u.configuration_session_id AND c.archived_at IS NULL
                      AND CAST(s.session_id AS BINARY(256))=CAST(u.configuration_session_id AS BINARY(256))
                      AND CAST(c.id AS BINARY(256))=CAST(u.configuration_session_id AS BINARY(256))))
                """, (rs, n) -> {
            if (!sha256Hex(receipt.draft()).equals(rs.getString(1)) || !receipt.digest().equals(rs.getString(2))
                    || !receipt.proof().equals(rs.getString(5))) return null;
            var input = decode(receipt.json(), PlanReceipt.class);
            if (receipt.id() != input.planId() || input.submittedVersion() != rs.getLong(3)
                    || !Objects.equals(input.configurationSessionId(), rs.getString(4))) return null;
            return new OriginalPlan(input, rs.getLong(6) > input.submittedVersion());
        }, receipt.id(), receipt.actor());
        if (plans.size() != 1 || plans.get(0) == null) return false;
        var plan = plans.get(0);
        var input = plan.input();
        if (!input.probeIds().isEmpty()) {
            // Scope changes unlink old probes. The original selection and current owner access must still hold.
            var probes = new NamedParameterJdbcTemplate(jdbc).queryForList("""
                    SELECT p.id FROM monitor_probe p JOIN ai_ops_network_probe n ON n.probe_id=p.id
                    WHERE n.plan_id=:plan AND (n.linked=TRUE OR :advanced=TRUE) AND p.id IN (:ids) AND p.created_by=:actor
                      AND p.managed=FALSE AND p.retired_at IS NULL AND p.trigger_mode='LEGACY'
                    """, Map.of("ids", input.probeIds(), "plan", receipt.id(), "actor", receipt.actor(),
                    "advanced", plan.advanced()), Long.class);
            if (!Set.copyOf(probes).equals(Set.copyOf(input.probeIds()))) return false;
        }
        return currentHosts(jdbc, targets, input.targetType(), input.targetIds());
    }

    private record OriginalPlan(PlanReceipt input, boolean advanced) {}

    private static boolean currentScan(JdbcTemplate jdbc, Accepted receipt, DraftTargets.Snapshot original) {
        var scans = jdbc.query("""
                SELECT s.submission_key_digest,s.request_digest,s.ai_session_id,s.request_snapshot_json
                FROM host_security_scan s JOIN ai_chat_session c ON c.id=s.ai_session_id AND c.user_id=s.actor_user_id
                WHERE s.id=? AND s.actor_user_id=? AND s.scan_type='MANUAL' AND s.scheduled_task_id IS NULL
                  AND s.occurrence_id IS NULL AND s.active_schedule_key IS NULL AND c.archived_at IS NULL
                  AND (s.active_session_id IS NULL OR CAST(s.active_session_id AS BINARY(256))=CAST(s.ai_session_id AS BINARY(256)))
                  AND CAST(c.id AS BINARY(256))=CAST(s.ai_session_id AS BINARY(256))
                """, (rs, n) -> {
            if (!sha256Hex(receipt.draft()).equals(rs.getString(1)) || !receipt.digest().equals(rs.getString(2))) return null;
            var input = decode(rs.getString(4), ScanInput.class);
            return receipt.json().equals(scanJson(receipt.id(), rs.getString(3), input)) ? input : null;
        }, receipt.id(), receipt.actor());
        if (scans.size() != 1 || scans.get(0) == null) return false;
        var targets = jdbc.query("SELECT agent_id,generation FROM host_security_scan_target WHERE scan_id=?",
                (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)), receipt.id());
        if (!original.generations().entrySet().equals(Set.copyOf(targets))) return false;
        return currentHosts(jdbc, original, "agent", scans.get(0).targetAgentIds());
    }

    private static boolean currentHosts(JdbcTemplate jdbc, DraftTargets.Snapshot targets, String type, List<String> ids) {
        if (ids.isEmpty()) return type == null && targets.equals(DraftTargets.Snapshot.EMPTY);
        var named = new NamedParameterJdbcTemplate(jdbc);
        if (targets.generations().isEmpty()) return false;
        String scope = "i.agent_id IN (:ids)";
        List<?> selected = ids;
        if ("cluster".equals(type)) {
            if (!targets.revisions().keySet().equals(Set.copyOf(ids))) return false;
            selected = ids.stream().map(Long::valueOf).toList();
            var revisions = named.query("SELECT id,membership_revision FROM cluster WHERE id IN (:ids)",
                    Map.of("ids", selected),
                    (rs, n) -> Map.entry(Long.toString(rs.getLong(1)), rs.getLong(2)));
            if (!targets.revisions().entrySet().equals(Set.copyOf(revisions))) return false;
            scope = """
                    EXISTS (SELECT 1 FROM cluster_agent m WHERE m.cluster_id IN (:ids) AND m.agent_id=i.agent_id
                        AND CAST(m.agent_id AS BINARY(256))=CAST(i.agent_id AS BINARY(256)))
                    """;
        } else if (!"agent".equals(type) || !targets.revisions().isEmpty()
                || !targets.generations().keySet().equals(Set.copyOf(ids))) return false;
        var live = named.query("""
                SELECT i.agent_id,i.generation FROM host_identity i JOIN agent a ON a.id=i.agent_id
                WHERE %s AND i.active=1 AND i.generation>0
                  AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                  AND (a.lifecycle_state IS NULL OR a.lifecycle_state<>'DELETING')
                LIMIT 51
                """.formatted(scope), Map.of("ids", selected), (rs, n) -> Map.entry(rs.getString(1), rs.getLong(2)));
        return targets.generations().entrySet().equals(Set.copyOf(live));
    }

}
