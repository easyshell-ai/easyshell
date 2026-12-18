package com.easyshell.server.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.HostActionRequest;
import com.easyshell.server.model.dto.HostBatchOperation.*;
import com.easyshell.server.security.ActiveUser;
import com.easyshell.server.security.UserSessionAccess;
import com.easyshell.server.service.provision.HostProvisionAttempts;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.easyshell.server.model.dto.HostBatchOperation.Applicability.EXECUTABLE;

@Slf4j
@Service
public class HostBatchService {
    private static final Duration PREVIEW_TTL = Duration.ofMinutes(5);
    private static final Duration EXPANSION_TTL = Duration.ofHours(24);
    private static final Duration CLAIM_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_TARGETS = 100;
    private static final int RECEIPT_PAGE = 50;
    private static final Set<String> SAFE_PROVISION_FAILURES = Set.of("EXECUTOR_REJECTED", "PREFLIGHT_DEADLINE",
            "TRANSPORT_REVIEW_REQUIRED");
    private static final Set<String> SAFE_ADMISSION_FAILURES = Set.of("PROVISION_OWNER_NOT_READY",
            "PROVISION_OWNER_LOST", "APPROVED_ARTIFACT_REQUIRED", "AGENT_MIGRATION_TARGET_UNVERIFIED",
            "MANAGED_SSH_TRUST_UNAVAILABLE", "MANAGED_SSH_CREDENTIAL_UNAVAILABLE",
            "BATCH_APPROVAL_SESSION_EXPIRED", "BATCH_APPROVAL_SESSION_REVOKED");

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper json;
    private final UserSessionAccess sessions;
    private final HostBatchTargets targets;
    private final HostLifecycleService lifecycle;
    private final ManagedHostLifecycleService managed;
    private final AgentConfigService config;
    private final HostActionService actions;
    private final HostProvisionAttempts attempts;
    private final TransactionTemplate tx;

    public HostBatchService(JdbcTemplate jdbc, ObjectMapper json, UserSessionAccess sessions, HostBatchTargets targets,
                            HostIdentityService identities, HostLifecycleService lifecycle,
                            ManagedHostLifecycleService managed, AgentConfigService config, HostActionService actions,
                            HostProvisionAttempts attempts, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.json = json;
        this.sessions = sessions;
        this.targets = targets;
        this.lifecycle = lifecycle;
        this.managed = managed;
        this.config = config;
        this.actions = actions;
        this.attempts = attempts;
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public record ApprovalSession(long generation, String tokenId, Instant expiresAt) {
        private boolean sameGrant(ApprovalSession other) {
            return generation == other.generation() && tokenId.equals(other.tokenId());
        }

        private boolean currentTime() {
            return expiresAt != null && expiresAt.isAfter(Instant.now());
        }
    }

    public Preview preview(Request request, ActiveUser actor, ApprovalSession session) {
        validateTargets(request);
        Map<String, Object> values = normalizeValues(request.action(), request.values());
        return tx.execute(ignored -> {
            requireCurrentSession(actor, session);
            Instant now = Instant.now();
            Instant expiry = now.plus(PREVIEW_TTL);
            if (session.expiresAt().isBefore(expiry)) expiry = session.expiresAt();
            String id = UUID.randomUUID().toString();
            String suggested = request.action() == Action.MIGRATE_CONNECTION ? targets.suggestedUrl() : null;
            jdbc.update("INSERT INTO host_batch_operation(id,actor_id,session_generation,session_token_id,action,"
                            + "values_json,suggested_url,created_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?)",
                    id, actor.id(), session.generation(), session.tokenId(), request.action().name(), writeValues(values), suggested,
                    Timestamp.from(now), Timestamp.from(expiry));
            List<PreviewTarget> preview = new ArrayList<>();
            boolean choseCanary = false;
            var assessments = targets.preview(request.action(), request.targets(), values, actor.id(), suggested);
            for (Target target : request.targets()) {
                var state = assessments.get(preview.size());
                boolean canary = request.action() == Action.MIGRATE_CONNECTION
                        && !choseCanary && state.applicability() == EXECUTABLE;
                choseCanary |= canary;
                jdbc.update("""
                        INSERT INTO host_batch_target(batch_id,position,target_key,agent_id,credential_id,label,ip,
                            generation,applicability,preview_reason,current_url,canary,fingerprint,status)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'PREVIEW')
                        """, id, preview.size(), target.key(), target.agentId(), target.credentialId(),
                        state.label(), state.ip(), state.generation(), state.applicability().name(), state.reason(),
                        state.currentUrl(), canary, state.fingerprint());
                preview.add(new PreviewTarget(target.agentId(), target.credentialId(), state.label(), state.ip(),
                        state.applicability(), state.reason(), state.currentUrl(), state.currentValues(), canary));
            }
            return new Preview(id, request.action(), expiry, values, suggested, List.copyOf(preview));
        });
    }

    public Receipt confirm(String id, ActiveUser actor, ApprovalSession session) {
        var batch = tx.execute(ignored -> {
            var approval = batch(id, actor, true);
            requireApprovalSession(approval, session);
            if (approval.confirmedAt() != null) {
                requireCurrentSession(actor, session);
                return approval;
            }
            Instant now = Instant.now();
            if (!approval.expiresAt().isAfter(now)) throw rejected("BATCH_PREVIEW_EXPIRED");
            var all = rows(id);
            lockAdmissionTargets(approval, all);
            requireCurrentSession(actor, session);
            all.forEach(row -> requireUnchanged(approval, row));
            if (!approval.expiresAt().isAfter(Instant.now())) throw rejected("BATCH_PREVIEW_EXPIRED");
            for (var row : all) {
                if (row.applicability() != EXECUTABLE) {
                    jdbc.update("UPDATE host_batch_target SET status='SKIPPED',reason=preview_reason "
                            + "WHERE batch_id=? AND position=?", id, row.position());
                } else {
                    String status = approval.action() == Action.MIGRATE_CONNECTION && !row.canary() ? "HELD" : "PENDING";
                    jdbc.update("UPDATE host_batch_target SET status=? WHERE batch_id=? AND position=?",
                            status, id, row.position());
                }
            }
            jdbc.update("UPDATE host_batch_operation SET confirmed_at=? WHERE id=?", Timestamp.from(now), id);
            return approval;
        });
        dispatchPending(batch, actor, session);
        return receipt(id, actor, session);
    }

    public Receipt expand(String id, ActiveUser actor, ApprovalSession session) {
        var batch = tx.execute(ignored -> {
            var approval = batch(id, actor, true);
            requireApprovalSession(approval, session);
            if (approval.action() != Action.MIGRATE_CONNECTION || approval.confirmedAt() == null) {
                throw rejected("BATCH_EXPANSION_UNAVAILABLE");
            }
            if (approval.expandedAt() != null) {
                requireCurrentSession(actor, session);
                return approval;
            }
            var all = rows(id);
            var held = all.stream().filter(row -> "HELD".equals(row.status())).toList();
            if (held.isEmpty() || !approval.confirmedAt().plus(EXPANSION_TTL).isAfter(Instant.now())) {
                throw rejected("BATCH_EXPANSION_UNAVAILABLE");
            }
            lockAdmissionTargets(approval, all);
            requireCurrentSession(actor, session);
            if (!verifiedCanary(approval, all)) throw rejected("BATCH_CANARY_NOT_VERIFIED");
            held.forEach(row -> requireUnchanged(approval, row));
            jdbc.update("UPDATE host_batch_target SET status='PENDING' WHERE batch_id=? AND status='HELD'", id);
            jdbc.update("UPDATE host_batch_operation SET expanded_at=? WHERE id=?", Timestamp.from(Instant.now()), id);
            return approval;
        });
        dispatchPending(batch, actor, session);
        return receipt(id, actor, session);
    }

    public Preview retry(String id, ActiveUser actor, ApprovalSession session) {
        var batch = batch(id, actor, false);
        if (batch.confirmedAt() == null) throw missing();
        reconcile(List.of(id));
        return tx.execute(ignored -> {
            requireCurrentSession(actor, session);
            var current = rows(id);
            var retryable = new ArrayList<Target>();
            for (var row : current) {
                if (row.retryable()) {
                    retryable.add(row.target());
                } else if (!batch.session().sameGrant(session) && "PENDING".equals(row.status())
                        && withdrawPending(batch, row)) {
                    retryable.add(row.target());
                }
            }
            if (retryable.isEmpty()) throw rejected("BATCH_NO_SAFE_RETRY");
            return preview(new Request(batch.action(), retryable, batch.values()), actor, session);
        });
    }

    private boolean withdrawPending(Batch batch, Row row) {
        // A concurrent claim wins over the replacement preview. Only this transaction may move
        // a never-claimed row out of PENDING before creating the freshly scoped preview.
        return jdbc.update("UPDATE host_batch_target SET status='FAILED',reason='BATCH_APPROVAL_SESSION_CHANGED',retryable=1 "
                        + "WHERE batch_id=? AND position=? AND status='PENDING' AND claimed_at IS NULL AND reference_id IS NULL",
                batch.id(), row.position()) == 1;
    }

    public Receipt receipt(String id, ActiveUser actor, ApprovalSession session) {
        var batch = batch(id, actor, false);
        if (batch.confirmedAt() == null) throw missing();
        return receipts(List.of(batch), session).get(0);
    }

    private List<Receipt> receipts(List<Batch> batches, ApprovalSession session) {
        var ids = batches.stream().map(Batch::id).toList();
        reconcile(ids);
        // Re-read after conditional updates: a concurrent claim, heartbeat or retry may have won.
        var current = rows(ids);
        var verified = verifiedCanaries(batches, current, session);
        return batches.stream().map(batch -> present(batch, current.getOrDefault(batch.id(), List.of()),
                session, verified.contains(batch.id()))).toList();
    }

    private Receipt present(Batch batch, List<Row> current, ApprovalSession session, boolean verified) {
        boolean sameGrant = batch.session().sameGrant(session) && session.currentTime();
        boolean canContinue = verified && sameGrant && batch.confirmedAt().plus(EXPANSION_TTL).isAfter(Instant.now());
        boolean canResumePending = sameGrant && current.stream().anyMatch(row -> "PENDING".equals(row.status()));
        var presented = current.stream().map(row -> receiptTarget(row, sameGrant)).toList();
        return new Receipt(batch.id(), batch.action(), batch.values(), batch.confirmedAt(), presented, canContinue, canResumePending);
    }

    private static ReceiptTarget receiptTarget(Row row, boolean sameGrant) {
        boolean needsApproval = !sameGrant && "PENDING".equals(row.status());
        String status = needsApproval ? "FAILED" : "CLAIMED".equals(row.status()) ? "PENDING" : row.status();
        return new ReceiptTarget(row.target().agentId(), row.target().credentialId(), row.label(), row.ip(),
                row.applicability(), row.canary(), status, needsApproval ? "BATCH_APPROVAL_SESSION_CHANGED" : row.reason(),
                row.referenceType(), row.referenceId(), row.referenceCredentialId(), needsApproval || row.retryable());
    }

    public List<Receipt> recent(ActiveUser actor, ApprovalSession session, int limit) {
        var batches = jdbc.query("SELECT * FROM host_batch_operation WHERE actor_id=? AND confirmed_at IS NOT NULL "
                        + "ORDER BY confirmed_at DESC,id DESC LIMIT ?", this::readBatch, actor.id(), limit);
        var result = new ArrayList<Receipt>(batches.size());
        for (int start = 0; start < batches.size(); start += RECEIPT_PAGE) {
            result.addAll(receipts(batches.subList(start, Math.min(start + RECEIPT_PAGE, batches.size())), session));
        }
        return List.copyOf(result);
    }

    /**
     * Only a committed PENDING -> CLAIMED transition grants permission to dispatch.
     * Lost HTTP responses can replay approval and resume never-claimed rows, never a claimed row.
     */
    private void dispatchPending(Batch batch, ActiveUser actor, ApprovalSession session) {
        for (var row : rows(batch.id())) {
            if (!"PENDING".equals(row.status())) continue;
            int changed = jdbc.update("UPDATE host_batch_target SET status='CLAIMED',claimed_at=? "
                            + "WHERE batch_id=? AND position=? AND status='PENDING'",
                    Timestamp.from(Instant.now()), batch.id(), row.position());
            if (changed != 1) continue;
            try {
                dispatch(batch, row, actor, session);
            } catch (BusinessException failure) {
                String reason = HostBatchTargets.reason(failure);
                boolean stale = "BATCH_PREVIEW_STALE".equals(reason) || changedAfterRejection(batch, row);
                failClaim(batch, row, stale ? "SKIPPED" : "FAILED", stale ? "BATCH_PREVIEW_STALE" : reason,
                        stale || SAFE_ADMISSION_FAILURES.contains(reason));
            } catch (RuntimeException failure) {
                log.warn("Host batch dispatch outcome unavailable for receipt {} target {}: {}",
                        batch.id(), row.position(), failure.getClass().getSimpleName());
                failClaim(batch, row, "UNKNOWN", "DISPATCH_OUTCOME_UNKNOWN", false);
            }
        }
    }

    private boolean changedAfterRejection(Batch batch, Row row) {
        try {
            return !row.fingerprint().equals(targets.assess(batch.action(), row.target(), batch.values(),
                    batch.actorId()).fingerprint());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void dispatch(Batch batch, Row row, ActiveUser actor, ApprovalSession session) {
        String agentId = row.target().agentId();
        Long credentialId = row.target().credentialId();
        switch (batch.action()) {
            case REMOVE_RECORD -> lifecycle.removeBatchHost(agentId, actor.id(), actor.username(), generation -> {
                assertFence(batch, row, actor, session);
                bind(batch, row, "COMPLETED", "HOST_IDENTITY", agentId + ":" + generation);
            });
            case ARCHIVE -> tx.executeWithoutResult(ignored -> attempts.archiveLinked(credentialId, () -> {
                assertFence(batch, row, actor, session);
                bind(batch, row, "COMPLETED", "CREDENTIAL", credentialId.toString());
            }));
            case UNINSTALL, REINSTALL -> tx.executeWithoutResult(ignored -> {
                attempts.lockForSave();
                lockIdentity(agentId);
                lockCredentials(agentId);
                var state = assertFence(batch, row, actor, session);
                var confirmation = attempts.prepareLinkedConfirmation(state.managedCredential(), batch.action().name());
                attempts.consumeLinkedConfirmation(state.managedCredential(), confirmation,
                        id -> bind(batch, row, "ACCEPTED", "PROVISION_ATTEMPT", id));
            });
            case RESTART_AGENT -> {
                var request = new HostActionRequest();
                request.setAction(HostActionService.RESTART_AGENT);
                request.setExpectedGeneration(row.generation());
                request.setConfirm(true);
                actions.request(agentId, request, actor, id -> {
                    assertFence(batch, row, actor, session);
                    bind(batch, row, "ACCEPTED", "HOST_ACTION", id);
                });
            }
            case UPDATE_CONFIG -> tx.executeWithoutResult(ignored -> {
                lockIdentity(agentId);
                assertFence(batch, row, actor, session);
                var desired = config.updateHostConfig(new ReviewedHost(agentId, row.generation()), batch.values(),
                        actor.id(), actor.username());
                bind(batch, row, targets.connected(agentId) ? "ACCEPTED" : "AWAITING_ONLINE",
                        "CONFIG_HASH", desired.desiredHash());
            });
            case MIGRATE_CONNECTION -> {
                // This read is before the SSH reachability check. The mutating command is
                // authorized again in the domain admission transaction, after the check.
                tx.executeWithoutResult(ignored -> assertFence(batch, row, actor, session));
                var result = managed.migrate(new ReviewedHost(agentId, row.generation()),
                        (String) batch.values().get("targetUrl"), true,
                        actor.id(), actor.username(), create -> tx.execute(ignored -> {
                            lockOwnerRow();
                            lockIdentity(agentId);
                            lockCredentials(agentId);
                            assertFence(batch, row, actor, session);
                            var sessionCreated = create.get();
                            bind(batch, row, "ACCEPTED", "BOOTSTRAP_SESSION", sessionCreated.id());
                            return sessionCreated;
                        }));
                if (result == null) throw rejected("BATCH_PREVIEW_STALE");
                if ("UNKNOWN".equals(result.executionStatus())) {
                    jdbc.update("UPDATE host_batch_target SET status='UNKNOWN',reason='MIGRATION_OUTCOME_UNKNOWN' "
                                    + "WHERE batch_id=? AND position=? AND status='ACCEPTED'",
                            batch.id(), row.position());
                }
            }
        }
    }

    private HostBatchTargets.Assessment assertFence(Batch batch, Row row, ActiveUser actor, ApprovalSession session) {
        requireCurrentSession(actor, session);
        return requireUnchanged(batch, row);
    }

    private void requireCurrentSession(ActiveUser actor, ApprovalSession session) {
        // In an admission transaction this joins the existing identity-first lock order.
        // UserSessionAccess obtains both sys_user and refresh-generation locks and holds
        // them until commit, so account revocation cannot race a domain reference write.
        try {
            sessions.requireCurrent(actor.id(), session.generation());
        } catch (BusinessException revoked) {
            if (revoked.getCode() != 401 && revoked.getCode() != 403) throw revoked;
            throw new BusinessException(revoked.getCode(), "BATCH_APPROVAL_SESSION_REVOKED", "BATCH_APPROVAL_SESSION_REVOKED");
        }
        if (!session.currentTime()) {
            throw new BusinessException(401, "BATCH_APPROVAL_SESSION_EXPIRED", "BATCH_APPROVAL_SESSION_EXPIRED");
        }
    }

    private HostBatchTargets.Assessment requireUnchanged(Batch batch, Row row) {
        var current = targets.assess(batch.action(), row.target(), batch.values(), batch.actorId());
        if (!row.fingerprint().equals(current.fingerprint())) throw rejected("BATCH_PREVIEW_STALE");
        return current;
    }

    private void lockAdmissionTargets(Batch batch, List<Row> rows) {
        if (Set.of(Action.REMOVE_RECORD, Action.ARCHIVE, Action.UNINSTALL, Action.REINSTALL,
                Action.MIGRATE_CONNECTION).contains(batch.action())) lockOwnerRow();
        var agentIds = rows.stream().map(row -> row.target().agentId()).filter(Objects::nonNull).distinct().sorted().toList();
        agentIds.forEach(this::lockIdentity);
        if (batch.action() == Action.REMOVE_RECORD) {
            agentIds.forEach(id -> lifecycle.associatedCredentials(id, true).forEach(this::lockCredential));
        } else if (Set.of(Action.UNINSTALL, Action.REINSTALL, Action.MIGRATE_CONNECTION).contains(batch.action())) {
            agentIds.forEach(this::lockCredentials);
        }
        if (batch.action() == Action.ARCHIVE) {
            rows.stream().map(row -> row.target().credentialId()).filter(Objects::nonNull)
                    .distinct().sorted().forEach(this::lockCredential);
        }
    }

    private void lockOwnerRow() {
        jdbc.queryForList("SELECT id FROM host_provision_owner WHERE id=1 FOR UPDATE");
    }

    private void lockIdentity(String id) {
        // Don't allocate identity ledgers for arbitrary unavailable preview targets.
        jdbc.queryForList("SELECT generation FROM host_identity WHERE agent_id=? FOR UPDATE", id);
    }

    private void lockCredentials(String id) {
        targets.installations(id).stream().map(row -> ((Number) row.get("credential_id")).longValue())
                .distinct().sorted().forEach(this::lockCredential);
    }

    private void lockCredential(long id) {
        jdbc.queryForList("SELECT id FROM host_credential WHERE id=? FOR UPDATE", id);
    }

    private void bind(Batch batch, Row row, String status, String type, String reference) {
        int changed = jdbc.update("UPDATE host_batch_target SET status=?,reference_type=?,reference_id=? "
                        + "WHERE batch_id=? AND position=? AND status='CLAIMED' AND reference_id IS NULL",
                status, type, reference, batch.id(), row.position());
        if (changed != 1) throw rejected("BATCH_CLAIM_NO_LONGER_VALID");
    }

    private void failClaim(Batch batch, Row row, String status, String reason, boolean retryable) {
        failClaim(batch.id(), row.position(), status, reason, retryable);
    }

    private void failClaim(String batchId, int position, String status, String reason, boolean retryable) {
        jdbc.update("UPDATE host_batch_target SET status=?,reason=?,retryable=? "
                        + "WHERE batch_id=? AND position=? AND status='CLAIMED' AND reference_id IS NULL",
                status, reason, retryable, batchId, position);
    }

    private void reconcile(List<String> batchIds) {
        // Each join is keyed to at most one domain row. Only the approval/dispatch path can claim work.
        var candidates = new HashMap<String, List<Candidate>>();
        named.query("""
                SELECT t.batch_id,t.position,t.status,t.claimed_at,t.reference_type,t.reference_id,
                       h.status AS action_status,h.error,
                       p.status AS attempt_status,p.summary,p.finalize_state,
                       s.status AS migration_status,s.reconnect_verified_at,s.installer_verified_at,s.expires_at,
                       a.id AS config_agent,c.config_json
                FROM host_batch_target t
                LEFT JOIN host_action h ON t.reference_type='HOST_ACTION' AND h.id=t.reference_id
                    AND h.agent_id=t.agent_id AND h.generation=t.generation
                LEFT JOIN host_provision_attempt p ON t.reference_type='PROVISION_ATTEMPT' AND p.id=t.reference_id
                LEFT JOIN agent_bootstrap_session s ON t.reference_type='BOOTSTRAP_SESSION' AND s.id=t.reference_id
                    AND s.agent_id=t.agent_id AND s.generation=t.generation AND s.operation='MIGRATE_URL'
                LEFT JOIN host_identity i ON t.reference_type='CONFIG_HASH' AND i.agent_id=t.agent_id
                    AND i.active=1 AND i.generation>0 AND i.generation=t.generation
                    AND OCTET_LENGTH(i.agent_id)=OCTET_LENGTH(t.agent_id)
                    AND CAST(i.agent_id AS BINARY(256))=CAST(t.agent_id AS BINARY(256))
                LEFT JOIN agent a ON a.id=i.agent_id
                    AND OCTET_LENGTH(a.id)=OCTET_LENGTH(i.agent_id)
                    AND CAST(a.id AS BINARY(256))=CAST(i.agent_id AS BINARY(256))
                LEFT JOIN agent_config_override c ON c.agent_id=a.id
                    AND OCTET_LENGTH(c.agent_id)=OCTET_LENGTH(a.id)
                    AND CAST(c.agent_id AS BINARY(256))=CAST(a.id AS BINARY(256))
                WHERE t.batch_id IN (:ids) AND (
                    (t.status='CLAIMED' AND t.claimed_at IS NOT NULL AND t.reference_id IS NULL)
                    OR (t.status IN ('ACCEPTED','AWAITING_ONLINE','UNKNOWN')
                        AND t.reference_type IN ('HOST_ACTION','PROVISION_ATTEMPT','BOOTSTRAP_SESSION','CONFIG_HASH')
                        AND NOT (t.status='UNKNOWN' AND t.reference_type='CONFIG_HASH')))
                ORDER BY t.batch_id,t.position
                """, Map.of("ids", batchIds), rs -> {
            String status = rs.getString("status");
            Outcome outcome = "CLAIMED".equals(status) ? null : switch (rs.getString("reference_type")) {
                case "HOST_ACTION" -> restartOutcome(rs.getString("action_status"), rs.getString("error"));
                case "PROVISION_ATTEMPT" -> provisionOutcome(rs.getString("attempt_status"),
                        rs.getString("summary"), rs.getString("finalize_state"));
                case "BOOTSTRAP_SESSION" -> migrationOutcome(rs.getString("migration_status"),
                        rs.getTimestamp("reconnect_verified_at") != null, rs.getTimestamp("installer_verified_at") != null,
                        instant(rs.getTimestamp("expires_at")));
                case "CONFIG_HASH" -> rs.getString("config_agent") == null ? unknown("AGENT_GENERATION_CHANGED") : null;
                default -> null;
            };
            var row = new Candidate(rs.getString("batch_id"), rs.getInt("position"), status,
                    instant(rs.getTimestamp("claimed_at")), rs.getString("reference_id"),
                    rs.getString("config_agent"), rs.getString("config_json"), outcome);
            candidates.computeIfAbsent(row.batchId(), ignored -> new ArrayList<>()).add(row);
        });
        HostBatchConfig desired = null;
        for (String id : batchIds) {
            for (var row : candidates.getOrDefault(id, List.of())) {
                if (row.configAgent() != null && desired == null) desired = new HostBatchConfig(config);
                applyOutcome(row, desired);
            }
        }
    }

    private void applyOutcome(Candidate row, HostBatchConfig desired) {
        if ("CLAIMED".equals(row.status())) {
            if (row.claimedAt().plus(CLAIM_TIMEOUT).isBefore(Instant.now())) {
                failClaim(row.batchId(), row.position(), "UNKNOWN", "DISPATCH_OUTCOME_UNKNOWN", false);
            }
            return;
        }
        Outcome outcome = row.outcome();
        if (row.configAgent() != null) {
            outcome = !AgentConfigService.hash(desired.desired(row.configJson())).equals(row.referenceId())
                    ? unknown("CONFIG_SUPERSEDED")
                    : new Outcome(targets.connected(row.configAgent()) ? "ACCEPTED" : "AWAITING_ONLINE", null, false);
        }
        if (outcome != null && !row.status().equals(outcome.status())) {
            jdbc.update("UPDATE host_batch_target SET status=?,reason=?,retryable=? "
                            + "WHERE batch_id=? AND position=? AND status=? AND reference_id=?",
                    outcome.status(), outcome.reason(), outcome.retryable(), row.batchId(), row.position(),
                    row.status(), row.referenceId());
        }
    }

    private static Outcome restartOutcome(String status, String error) {
        if (status == null) return unknown("DOMAIN_REFERENCE_UNAVAILABLE");
        return switch (status) {
            case "COMPLETED" -> completed();
            case "FAILED" -> failed("RESTART_FAILED", "SEND_FAILED".equals(error));
            case "UNKNOWN" -> unknown("RESTART_OUTCOME_UNKNOWN");
            default -> null;
        };
    }

    private static Outcome provisionOutcome(String status, String summary, String finalizeState) {
        if (status == null) return unknown("DOMAIN_REFERENCE_UNAVAILABLE");
        return switch (status) {
            case "INSTALLED_VERIFIED" -> completed();
            case "UNINSTALLED" -> "DONE".equals(finalizeState) ? completed()
                    : "FAILED".equals(finalizeState) ? unknown("UNINSTALL_FINALIZATION_PENDING") : null;
            case "INSTALLED_UNVERIFIED", "INTERRUPTED_UNKNOWN" -> unknown("PROVISION_OUTCOME_UNKNOWN");
            case "CANCELLED" -> failed("PROVISION_CANCELLED", false);
            case "FAILED" -> failed("PROVISION_FAILED", SAFE_PROVISION_FAILURES.contains(summary));
            default -> null;
        };
    }

    private static Outcome migrationOutcome(String status, boolean reconnect, boolean installer, Instant expiresAt) {
        if (status == null) return unknown("DOMAIN_REFERENCE_UNAVAILABLE");
        if ("COMPLETED".equals(status) && reconnect && installer) {
            return completed();
        }
        if ("FAILED".equals(status)) return failed("MIGRATION_FAILED", false);
        if (!"WAITING".equals(status) || expiresAt.isBefore(Instant.now())) {
            return unknown("MIGRATION_RECONNECT_UNVERIFIED");
        }
        return null;
    }

    private Set<String> verifiedCanaries(List<Batch> batches, Map<String, List<Row>> rows, ApprovalSession session) {
        var expected = new ArrayList<Object[]>();
        var references = new HashMap<String, String>();
        for (var batch : batches) {
            if (batch.action() != Action.MIGRATE_CONNECTION || batch.expandedAt() != null
                    || !batch.session().sameGrant(session) || !session.currentTime()
                    || !batch.confirmedAt().plus(EXPANSION_TTL).isAfter(Instant.now())) continue;
            var current = rows.getOrDefault(batch.id(), List.of());
            if (current.stream().noneMatch(row -> "HELD".equals(row.status()))) continue;
            var canary = current.stream().filter(Row::canary).findFirst().orElse(null);
            if (canary == null || canary.referenceId() == null) continue;
            references.put(batch.id(), canary.referenceId());
            expected.add(new Object[]{batch.id(), batch.values().get("targetUrl")});
        }
        if (expected.isEmpty()) return Set.of();
        var verified = new HashSet<String>();
        named.query("""
                SELECT t.batch_id,s.id FROM host_batch_target t
                JOIN agent_bootstrap_session s ON s.id=t.reference_id AND s.agent_id=t.agent_id
                JOIN host_identity i ON i.agent_id=s.agent_id AND i.generation=s.generation AND i.active=1
                WHERE t.batch_id IN (:ids) AND t.canary=1 AND (t.batch_id,s.server_url) IN (:expected)
                  AND s.status='COMPLETED' AND s.reconnect_verified_at IS NOT NULL AND s.installer_verified_at IS NOT NULL
                  AND s.id=(SELECT latest.id FROM agent_bootstrap_session latest
                            WHERE latest.agent_id=i.agent_id AND latest.generation=i.generation
                              AND latest.operation='MIGRATE_URL' ORDER BY latest.created_at DESC,latest.id DESC LIMIT 1)
                """, Map.of("ids", references.keySet(), "expected", expected), rs -> {
            if (rs.getString(2).equals(references.get(rs.getString(1)))) verified.add(rs.getString(1));
        });
        return verified;
    }

    private boolean verifiedCanary(Batch batch, List<Row> rows) {
        var canary = rows.stream().filter(Row::canary).findFirst().orElse(null);
        if (canary == null || canary.referenceId() == null) return false;
        var latest = jdbc.queryForList("""
                SELECT s.id FROM agent_bootstrap_session s JOIN host_identity i
                  ON i.agent_id=s.agent_id AND i.generation=s.generation AND i.active=1
                WHERE s.agent_id=? AND s.operation='MIGRATE_URL'
                ORDER BY s.created_at DESC,s.id DESC LIMIT 1
                """, String.class, canary.target().agentId());
        if (!latest.equals(List.of(canary.referenceId()))) return false;
        var evidence = jdbc.queryForList("""
                SELECT id FROM agent_bootstrap_session WHERE id=? AND status='COMPLETED' AND server_url=?
                AND reconnect_verified_at IS NOT NULL AND installer_verified_at IS NOT NULL
                """, String.class, canary.referenceId(), batch.values().get("targetUrl"));
        return evidence.size() == 1;
    }

    private static Outcome completed() { return new Outcome("COMPLETED", null, false); }
    private static Outcome unknown(String reason) { return new Outcome("UNKNOWN", reason, false); }
    private static Outcome failed(String reason, boolean retryable) { return new Outcome("FAILED", reason, retryable); }

    private Batch batch(String id, ActiveUser actor, boolean lock) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw missing();
        var found = jdbc.query("SELECT * FROM host_batch_operation WHERE id=? AND actor_id=?" + (lock ? " FOR UPDATE" : ""),
                this::readBatch, id, actor.id());
        if (found.size() != 1) throw missing();
        return found.get(0);
    }

    private Batch readBatch(ResultSet rs, int index) throws SQLException {
        String id = rs.getString("id");
        if (!id.matches("[a-f0-9-]{36}")) throw missing();
        return new Batch(id, rs.getLong("actor_id"),
                new ApprovalSession(rs.getLong("session_generation"), rs.getString("session_token_id"), null),
                Action.valueOf(rs.getString("action")), readValues(rs.getString("values_json")),
                instant(rs.getTimestamp("expires_at")), instant(rs.getTimestamp("confirmed_at")),
                instant(rs.getTimestamp("expanded_at")));
    }

    private List<Row> rows(String batchId) {
        return rows(List.of(batchId)).getOrDefault(batchId, List.of());
    }

    private Map<String, List<Row>> rows(List<String> ids) {
        var result = new HashMap<String, List<Row>>();
        named.query("""
                SELECT t.*, a.credential_id AS reference_credential_id FROM host_batch_target t
                LEFT JOIN host_provision_attempt a ON t.reference_type='PROVISION_ATTEMPT' AND a.id=t.reference_id
                WHERE t.batch_id IN (:ids) ORDER BY t.batch_id,t.position
                """, Map.of("ids", ids), rs -> {
            var row = new Row(rs.getInt("position"),
                    new Target(rs.getString("agent_id"), rs.getObject("credential_id", Long.class)),
                    rs.getString("label"), rs.getString("ip"), rs.getObject("generation", Long.class),
                    Applicability.valueOf(rs.getString("applicability")), rs.getBoolean("canary"),
                    rs.getString("fingerprint"), rs.getString("status"), rs.getString("reason"),
                    rs.getString("reference_type"), rs.getString("reference_id"),
                    rs.getObject("reference_credential_id", Long.class),
                    instant(rs.getTimestamp("claimed_at")), rs.getBoolean("retryable"));
            result.computeIfAbsent(rs.getString("batch_id"), ignored -> new ArrayList<>()).add(row);
        });
        return result;
    }

    private static void requireApprovalSession(Batch batch, ApprovalSession session) {
        if (!batch.session().sameGrant(session)) throw missing();
    }

    private static void validateTargets(Request request) {
        if (request == null || request.action() == null || request.targets() == null || request.targets().isEmpty()
                || request.targets().size() > MAX_TARGETS) throw invalid("INVALID_BATCH_SCOPE");
        var keys = new HashSet<String>();
        for (Target target : request.targets()) {
            if (target == null || (target.agentId() == null) == (target.credentialId() == null)
                    || target.agentId() != null && !target.agentId().matches("[A-Za-z0-9_.:-]{1,64}")
                    || target.credentialId() != null && target.credentialId() <= 0) throw invalid("INVALID_BATCH_TARGET");
            if (!keys.add(target.key().toLowerCase(Locale.ROOT))) throw invalid("DUPLICATE_BATCH_TARGET");
        }
    }

    private static Map<String, Object> normalizeValues(Action action, Map<String, Object> input) {
        var values = input == null ? Map.<String, Object>of() : input;
        if (action == Action.UPDATE_CONFIG) {
            if (values.isEmpty()) throw invalid("BATCH_CONFIG_VALUES_REQUIRED");
            Object interval = values.get("heartbeatInterval");
            if (interval instanceof Number number) {
                var normalized = new java.util.LinkedHashMap<>(values);
                normalized.put("heartbeatInterval", number.toString());
                return AgentConfigService.normalizeEdits(normalized);
            }
            return AgentConfigService.normalizeEdits(values);
        }
        if (action == Action.MIGRATE_CONNECTION) {
            if (values.size() != 1 || !(values.get("targetUrl") instanceof String url) || url.length() > 512) {
                throw invalid("TARGET_URL_REQUIRED");
            }
            String normalized = AgentServerUrlService.trimUrl(url);
            if (normalized.isEmpty()) throw invalid("TARGET_URL_REQUIRED");
            AgentServerUrlService.validateOrigin(normalized);
            return Map.of("targetUrl", normalized);
        }
        if (!values.isEmpty()) throw invalid("BATCH_ACTION_VALUES_NOT_ALLOWED");
        return Map.of();
    }

    private Map<String, Object> readValues(String stored) {
        try {
            return json.readValue(stored, new TypeReference<>() { });
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unreadable batch values", failure);
        }
    }

    private String writeValues(Map<String, Object> values) {
        try {
            return json.writeValueAsString(values);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Unwritable batch values", failure);
        }
    }

    private static Instant instant(Timestamp timestamp) { return timestamp == null ? null : timestamp.toInstant(); }
    private static BusinessException missing() { return new BusinessException(404, "BATCH_NOT_FOUND", "BATCH_NOT_FOUND"); }
    private static BusinessException rejected(String code) { return new BusinessException(409, code, code); }
    private static BusinessException invalid(String code) { return new BusinessException(400, code, code); }

    private record Batch(String id, long actorId, ApprovalSession session, Action action, Map<String, Object> values,
                         Instant expiresAt, Instant confirmedAt, Instant expandedAt) { }
    private record Row(int position, Target target, String label, String ip, Long generation, Applicability applicability,
                       boolean canary, String fingerprint, String status, String reason, String referenceType,
                       String referenceId, Long referenceCredentialId, Instant claimedAt, boolean retryable) { }
    private record Outcome(String status, String reason, boolean retryable) { }
    private record Candidate(String batchId, int position, String status, Instant claimedAt, String referenceId,
                             String configAgent, String configJson, Outcome outcome) { }
}
