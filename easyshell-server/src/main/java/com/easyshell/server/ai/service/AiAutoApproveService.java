package com.easyshell.server.ai.service;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.entity.SystemConfig;
import com.easyshell.server.repository.SystemConfigRepository;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.AuditLogService;
import com.easyshell.server.service.DispatchConfirmationService;
import com.easyshell.server.service.DispatchConfirmationCreatedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * User-scoped auto-approval policy. FRONTEND is executed by the open chat page; BACKEND is
 * executed here so approved work continues after the page is closed or the browser is gone.
 * The normal dispatch chokepoint and confirmation HMAC remain the only execution path.
 */
@Service
public class AiAutoApproveService {
    private static final Logger log = LoggerFactory.getLogger(AiAutoApproveService.class);
    private static final String KEY_PREFIX = "ai.auto-approve.user.";
    private static final String CONFIG_GROUP = "ai";
    private static final Set<String> MODES = Set.of("FRONTEND", "BACKEND", "OFF");
    private static final Set<String> LEVELS = Set.of("LOW", "MEDIUM", "HIGH");
    private static final int MAX_PER_TICK = 20;

    private final SystemConfigRepository configs;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DispatchConfirmationService confirmations;
    private final LiteUserAccess users;
    private final AuditLogService audit;
    private final TransactionTemplate transaction;

    public AiAutoApproveService(SystemConfigRepository configs, JdbcTemplate jdbc, ObjectMapper json,
                                DispatchConfirmationService confirmations, LiteUserAccess users,
                                AuditLogService audit, PlatformTransactionManager transactions) {
        this.configs = configs;
        this.jdbc = jdbc;
        this.json = json;
        this.confirmations = confirmations;
        this.users = users;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record Policy(String mode, List<String> levels, String updatedAt) { }
    public record PolicyRequest(String mode, List<String> levels) { }

    public Policy get(Long userId) {
        return configs.findByConfigKey(key(userId)).map(this::parse).orElse(defaultPolicy());
    }

    @Transactional
    public Policy save(Long userId, PolicyRequest request, String sourceIp) {
        if (userId == null || userId <= 0) throw new BusinessException(401, "User authentication required");
        String mode = request == null || request.mode() == null ? "OFF"
                : request.mode().trim().toUpperCase(Locale.ROOT);
        if (!MODES.contains(mode)) throw new BusinessException(400, "AUTO_APPROVE_MODE_INVALID");
        List<String> levels = new ArrayList<>(new LinkedHashSet<>(
                (request == null || request.levels() == null ? List.<String>of() : request.levels())
                        .stream().filter(item -> item != null)
                        .map(item -> item.trim().toUpperCase(Locale.ROOT))
                        .filter(LEVELS::contains).toList()));
        if ("BACKEND".equals(mode) && levels.isEmpty()) {
            throw new BusinessException(400, "AUTO_APPROVE_LEVELS_REQUIRED");
        }
        String value;
        try {
            value = json.writeValueAsString(Map.of("mode", mode, "levels", levels));
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot encode auto-approve policy", failure);
        }
        SystemConfig config = configs.findByConfigKey(key(userId)).orElseGet(() -> {
            SystemConfig created = new SystemConfig();
            created.setConfigKey(key(userId));
            created.setConfigGroup(CONFIG_GROUP);
            created.setDescription("AI auto-approve policy for user " + userId);
            return created;
        });
        config.setConfigValue(value);
        configs.saveAndFlush(config);
        var user = users.requireActive(userId);
        audit.logSync(userId, user.getUsername(), "AI_AUTO_APPROVE_POLICY", "user",
                String.valueOf(userId), "mode=" + mode + ";levels=" + levels, sourceIp, "success");
        return new Policy(mode, levels, config.getUpdatedAt() == null ? null : config.getUpdatedAt().toString());
    }

    /** Backend mode only: claim due confirmations and route them through the normal approval path. */
    /** Primary path: the confirmation event arrives after its admission transaction commits. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onConfirmationCreated(DispatchConfirmationCreatedEvent event) {
        if (event == null || !"ai_auto".equalsIgnoreCase(event.source())) return;
        tryAutoApprove(event.pendingTaskId(), event.userId(), event.riskLevel());
    }

    /** The continuation is the point at which a risk confirmation becomes actionable. */
    @org.springframework.context.event.EventListener
    public void onContinuationWaiting(ChatContinuationWaitingEvent event) {
        if (event == null || !"RISK_CONFIRMATION".equals(event.waitKind())) return;
        tryAutoApprove(event.waitRef(), event.userId(), null);
    }

    /** Reconciliation only (restart/lost event); new confirmations are handled by the event above. */
    @Scheduled(fixedDelayString = "${ai.auto-approve.interval-ms:60000}")
    public void approvePending() {
        List<SystemConfig> policies = configs.findByConfigGroup(CONFIG_GROUP).stream()
                .filter(item -> item.getConfigKey() != null && item.getConfigKey().startsWith(KEY_PREFIX))
                .toList();
        for (SystemConfig config : policies) {
            Long userId = userId(config.getConfigKey());
            Policy policy = parse(config);
            if (userId == null || !"BACKEND".equals(policy.mode()) || policy.levels().isEmpty()) continue;
            List<Pending> pending;
            String riskFilter = policy.levels().stream()
                    .map(level -> "'" + level + "'")
                    .collect(java.util.stream.Collectors.joining(","));
            try {
                // Include confirmations created before the policy was enabled: enabling backend
                // approval is an explicit decision to handle all still-pending requests.
                pending = jdbc.query("SELECT pending_task_id,risk_level FROM dispatch_confirmation "
                                + "WHERE status='pending' AND source='ai_auto' AND submitted_by=? "
                                + "AND expires_at > NOW(6) AND risk_level IN (" + riskFilter + ") "
                                + "ORDER BY created_at ASC LIMIT " + MAX_PER_TICK,
                        (rs, n) -> new Pending(rs.getString(1), rs.getString(2)), userId);
            } catch (RuntimeException unavailable) {
                log.warn("AI_AUTO_APPROVE_QUERY_FAILED user={} exception={}", userId,
                        unavailable.getClass().getSimpleName());
                continue;
            }
            for (Pending item : pending) {
                String risk = item.riskLevel() == null ? "" : item.riskLevel().toUpperCase(Locale.ROOT);
                if (!policy.levels().contains(risk)) continue;
                tryAutoApprove(item.pendingTaskId(), userId, risk);
            }
        }
    }

    private void tryAutoApprove(String pendingTaskId, Long userId, String riskLevel) {
        if (pendingTaskId == null || userId == null) return;
        String risk = riskLevel == null ? "" : riskLevel.toUpperCase(Locale.ROOT);
        if (risk.isBlank()) {
            try {
                risk = jdbc.queryForObject("SELECT risk_level FROM dispatch_confirmation "
                        + "WHERE pending_task_id=? AND source='ai_auto' AND submitted_by=?",
                        String.class, pendingTaskId, userId);
            } catch (RuntimeException unavailable) {
                return;
            }
            if (risk == null) return;
            risk = risk.toUpperCase(Locale.ROOT);
        }
        Policy policy = get(userId);
        if (!"BACKEND".equals(policy.mode()) || !policy.levels().contains(risk)) return;
        // A confirmation can only be auto-approved while the model is actually suspended on it.
        // Approving earlier leaves the tool loop without a continuation and dispatches silently.
        Integer waiting;
        try {
            waiting = jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_continuation "
                            + "WHERE wait_kind='RISK_CONFIRMATION' AND wait_ref=? AND state='WAITING'",
                    Integer.class, pendingTaskId);
        } catch (RuntimeException unavailable) {
            return;
        }
        if (waiting == null || waiting == 0) return;
        try {
            // AFTER_COMMIT listeners still have the completed transaction bound; use a new
            // transaction so the confirmation's own @Transactional method is not joined to it.
            transaction.executeWithoutResult(status -> confirmations.confirmAutomatically(pendingTaskId, userId));
            var user = users.requireActive(userId);
            audit.logSync(userId, user.getUsername(), "DISPATCH_CONFIRMATION_AUTO_APPROVE",
                    "task", pendingTaskId, "risk=" + risk + ";mode=BACKEND", null, "success");
        } catch (BusinessException rejected) {
            // 409 means a human/another worker won the same terminal decision.
            if (rejected.getCode() != 409) {
                log.warn("AI_AUTO_APPROVE_CONFIRM_REJECTED task={} code={}", pendingTaskId,
                        rejected.getCode());
            }
        } catch (RuntimeException failure) {
            log.warn("AI_AUTO_APPROVE_CONFIRM_FAILED task={} exception={}", pendingTaskId,
                    failure.getClass().getSimpleName());
        }
    }

    private Policy parse(SystemConfig config) {
        try {
            JsonNode node = json.readTree(config.getConfigValue());
            String mode = node == null ? "OFF" : node.path("mode").asText("OFF").toUpperCase(Locale.ROOT);
            if (!MODES.contains(mode)) mode = "OFF";
            List<String> levels = new ArrayList<>();
            JsonNode raw = node == null ? null : node.get("levels");
            if (raw != null && raw.isArray()) {
                raw.forEach(item -> {
                    String level = item.asText("").toUpperCase(Locale.ROOT);
                    if (LEVELS.contains(level) && !levels.contains(level)) levels.add(level);
                });
            }
            return new Policy(mode, levels,
                    config.getUpdatedAt() == null ? null : config.getUpdatedAt().toString());
        } catch (Exception invalid) {
            return defaultPolicy();
        }
    }

    private static Policy defaultPolicy() {
        return new Policy("OFF", List.of(), null);
    }

    private static String key(Long userId) {
        return KEY_PREFIX + userId;
    }

    private static Long userId(String key) {
        try {
            return Long.valueOf(key.substring(KEY_PREFIX.length()));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private record Pending(String pendingTaskId, String riskLevel) { }
}
