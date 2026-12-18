package com.easyshell.server.service.classification;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.InventoryAppearance;
import com.easyshell.server.model.dto.ClusterCustomFieldRequest;
import com.easyshell.server.security.LiteUserAccess;
import com.easyshell.server.service.ClusterCustomFieldService;
import com.easyshell.server.service.ClusterService;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;

import static com.easyshell.server.service.classification.RuleModels.*;
import static com.easyshell.server.service.classification.RuleRepository.timestamp;

@Service
public class RuleService {
    private static final Duration PREVIEW_TTL = Duration.ofMinutes(15);
    private final JdbcTemplate jdbc;
    private final RuleRepository rules;
    private final RulePreviewBasis basis;
    private final LiteUserAccess users;
    private final ClusterCustomFieldService fields;
    private final RuleShellService shell;
    private final ClusterService clusters;

    public RuleService(JdbcTemplate jdbc, RuleRepository rules, RulePreviewBasis basis, LiteUserAccess users,
                       ClusterCustomFieldService fields, RuleShellService shell, ClusterService clusters) {
        this.jdbc = jdbc;
        this.rules = rules;
        this.basis = basis;
        this.users = users;
        this.fields = fields;
        this.shell = shell;
        this.clusters = clusters;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Preview preview(Long clusterId, long actorId, Draft draft) {
        users.requireActive(actorId);
        validateDraft(clusterId, draft);
        Current current = clusterId == null ? null : current(clusterId);
        if (current != null && needsCalendarDefaults(draft.schedule())) {
            Schedule schedule = inheritCalendar(draft.schedule(), version(current).schedule());
            draft = new Draft(draft.name(), draft.description(), draft.rule(), schedule,
                    draft.autoAddFieldValues(), draft.baseRuleVersion(), draft.execution(), draft.customFields());
        }
        return preview(clusterId, actorId, draft, current, false);
    }

    private static boolean needsCalendarDefaults(Schedule schedule) {
        return schedule != null && (schedule.zone() == null || schedule.overlapPolicy() == null);
    }

    private static Schedule inheritCalendar(Schedule schedule, Schedule previous) {
        if (previous == null || schedule == null) return schedule;
        return new Schedule(schedule.frequency(), schedule.time(), schedule.dayOfWeek(),
                schedule.zone() == null ? previous.zone() : schedule.zone(),
                schedule.overlapPolicy() == null ? previous.overlapPolicy() : schedule.overlapPolicy());
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public AiPreview previewForAi(Long clusterId, long actorId, String name, String description,
                                  RuleNode proposedRule, Schedule schedule, Long baseRuleVersion) {
        users.requireActive(actorId);
        Current current = clusterId == null ? null : current(clusterId);
        Version previous = current == null ? null : requireAiEditable(current, actorId);
        if (previous != null) schedule = inheritCalendar(schedule, previous.schedule());
        String effectiveDescription = description == null && previous != null ? previous.description() : description;
        Draft draft = new Draft(name, effectiveDescription, proposedRule, schedule,
                previous == null ? null : previous.autoAddFieldValues(), baseRuleVersion,
                current == null ? null : Execution.KEEP, null);
        validateDraft(clusterId, draft);
        requireObservational(draft.rule());
        return new AiPreview(preview(clusterId, actorId, draft, current, true), draft, actorId,
                previous == null ? null : previous.name());
    }

    private Preview preview(Long clusterId, long actorId, Draft draft, Current current, boolean aiOnly) {
        Instant now = now();
        Instant next = RuleSchedule.nextAfter(draft.schedule(), now);
        long revision = clusterId == null ? 0 : requireRevision(clusterId, false);
        requireVersion(draft, current);
        validateShellAuthority(draft.rule(), actorId, executor(current, draft, actorId));
        if (!actorActive(executor(current, draft, actorId), false)) throw unavailableExecutor();
        requireNameAvailable(clusterId, draft.name().trim());
        validateFields(clusterId, draft);
        basis.requireTags(RuleEvaluator.tagIds(draft.rule()), false);
        var hosts = basis.hosts(actorId);
        var snapshot = basis.snapshot(clusterId, revision, current, draft, hosts, now, actorId);
        var view = new Preview(UUID.randomUUID().toString(), now.plus(PREVIEW_TTL), now, snapshot.counts(),
                revision, next, snapshot.references());
        rules.insertPreview(new StoredPreview(clusterId, actorId, draft, snapshot.fingerprint(),
                basis.scopeFingerprint(hosts), view, null, aiOnly), snapshot.hosts());
        return view;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<HostResult> previewHosts(long actorId, String previewId, Impact impact, int page, int size) {
        users.requireActive(actorId);
        validatePage(page, size);
        StoredPreview stored = requirePreview(previewId, actorId, false);
        if (stored.aiOnly()) throw missingPreview();
        requireFresh(stored, now());
        if (stored.clusterId() != null) current(stored.clusterId());
        if (!basis.scopeFingerprint(basis.hosts(actorId)).equals(stored.scopeFingerprint())) {
            throw RulePreviewBasis.changed();
        }
        var result = rules.previewHosts(previewId, impact, page, size);
        int expected = switch (impact) {
            case ADD -> stored.view().counts().add();
            case REMOVE -> stored.view().counts().remove();
            case RETAIN -> stored.view().counts().retain();
            case UNKNOWN -> stored.view().counts().unknown();
        };
        if (result.total() != expected) throw RulePreviewBasis.changed();
        return result;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Published publish(Long clusterId, long actorId, String previewId) {
        return publish(clusterId, actorId, previewId, null, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Published publishNew(long actorId, String previewId, InventoryAppearance appearance) {
        return publish(null, actorId, previewId, null, appearance.validated());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Published publishForAi(Long clusterId, long actorId, String previewId, Instant expiresAt) {
        return publish(clusterId, actorId, previewId, Objects.requireNonNull(expiresAt), null);
    }

    private Published publish(Long clusterId, long actorId, String previewId, Instant aiExpiresAt, InventoryAppearance appearance) {
        users.requireActive(actorId);
        // The existing parent is always first. For a new cluster, the preview row serializes creation.
        Long revision = clusterId == null ? Long.valueOf(0) : revision(clusterId, true);
        StoredPreview stored = requirePreview(previewId, actorId, true);
        if (!Objects.equals(clusterId, stored.clusterId()) || stored.aiOnly() != (aiExpiresAt != null)) {
            throw missingPreview();
        }
        if (stored.result() != null) {
            if (aiExpiresAt != null) throw conflict("RULE_PREVIEW_ALREADY_PUBLISHED", "The rule preview was already published");
            lockActors(actorId, actorId);
            return stored.result();
        }
        Draft draft = stored.draft();
        if (aiExpiresAt != null) {
            requireAiFresh(aiExpiresAt);
            requireObservational(draft.rule());
            if (draft.execution() == Execution.TAKE_OVER || draft.customFields() != null) throw aiManualEditor();
        }
        requireFresh(stored, now());
        if (revision == null) throw missingCluster();

        Current previous = clusterId == null ? null : current(clusterId);
        if (aiExpiresAt != null) {
            Map<String, Object> previousDefaults = previous == null ? Map.of()
                    : requireAiEditable(previous, actorId).autoAddFieldValues();
            if (!defaults(draft).equals(previousDefaults)) throw aiManualEditor();
        }
        requireVersion(draft, previous);
        if (revision != stored.view().membershipRevision()) throw RulePreviewBasis.changed();
        long executor = executor(previous, draft, actorId);
        validateShellAuthority(draft.rule(), actorId, executor);
        var hosts = basis.hosts(actorId);
        if (!basis.scopeFingerprint(hosts).equals(stored.scopeFingerprint())) throw RulePreviewBasis.changed();
        basis.lockIdentities(hosts);
        lockActors(actorId, executor);
        basis.lockHostStates(hosts);
        basis.requireTags(RuleEvaluator.tagIds(draft.rule()), true);
        if (RuleEvaluator.readsTagNames(draft.rule())) basis.lockTagNames(hosts);
        if (!hosts.equals(basis.hosts(actorId))) throw RulePreviewBasis.changed();

        Instant now = now();
        requireFresh(stored, now);
        Instant nextRefresh = RuleSchedule.nextAfter(draft.schedule(), now);
        if (!nextRefresh.equals(stored.view().nextRefreshAt())) throw RulePreviewBasis.changed();
        Map<String, Object> defaults = validateFields(clusterId, draft);
        var snapshot = basis.snapshot(clusterId, revision, previous, draft, hosts, now, actorId);
        if (!snapshot.fingerprint().equals(stored.fingerprint())) throw RulePreviewBasis.changed();
        if (aiExpiresAt != null) requireAiFresh(aiExpiresAt);

        long id = saveCluster(clusterId, actorId, draft, now);
        if (appearance != null && !appearance.usesDefaults()) {
            jdbc.update("UPDATE cluster SET appearance_icon=?,appearance_color=? WHERE id=?", appearance.icon(), appearance.color(), id);
        }
        if (draft.customFields() != null) defaults = reconcileFields(id, draft);
        long version = previous == null ? 1 : Math.addExact(previous.ruleVersion(), 1);
        long epoch = previous == null ? 1 : previous.pauseEpoch();
        var next = new Current(id, version, executor, RuleStatus.ENABLED, null, epoch, nextRefresh);
        rules.insertVersion(new Version(id, version, draft.name().trim(), draft.description(), draft.rule(),
                draft.schedule(), defaults, actorId, now, aiExpiresAt != null));
        if (previous == null) {
            rules.insertCurrent(next);
        } else {
            rules.updateCurrent(next);
            rules.finishOpenBatches(id, BatchStatus.SUPERSEDED, "RULE_VERSION_CHANGED", now);
        }
        var result = new Published(id, version, rules.insertBatch(id, version, epoch, executor, Trigger.PUBLISH,
                now, null, null, actorId));
        rules.consumePreview(previewId, actorId, result);
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<AiRule> listForAi(long actorId, int page, int size) {
        users.requireActive(actorId);
        validatePage(page, size);
        var visible = basis.visibleHostIds(actorId);
        var versions = rules.currentVersions(page, size);
        var ids = versions.items().stream().map(item -> item.current().clusterId()).toList();
        var counts = rules.visibleMemberCounts(ids, visible);
        var items = versions.items().stream().map(item -> aiRule(item.current(), requireCurrentVersion(item.version()),
                counts.getOrDefault(item.current().clusterId(), 0), false)).toList();
        return new Page<>(items, page, size, versions.total());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AiRule getForAi(long clusterId, long actorId) {
        users.requireActive(actorId);
        Current state = current(clusterId);
        return aiRule(state, version(state), visibleMembers(clusterId, basis.visibleHostIds(actorId)), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AiDeletion previewDeletionForAi(long clusterId, long actorId, long baseRuleVersion) {
        users.requireActive(actorId);
        long revision = requireRevision(clusterId, false);
        Current state = current(clusterId);
        if (state.ruleVersion() != baseRuleVersion) throw versionChanged();
        Version version = version(state);
        requireObservational(version.rule());
        int members = requireVisibleMembers(clusterId, actorId);
        return new AiDeletion(actorId, aiRule(state, version, members, true), revision, state.pauseEpoch(),
                basis.references(clusterId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteForAi(long actorId, AiDeletion approved, Instant expiresAt) {
        users.requireActive(actorId);
        if (actorId != approved.actorId()) throw new BusinessException(404, "Cluster rule preview not found");
        long id = approved.rule().clusterId();
        long revision = requireRevision(id, true);
        Current state = current(id);
        Version version = version(state);
        requireObservational(version.rule());
        lockActors(actorId, actorId);
        if (revision != approved.membershipRevision() || state.ruleVersion() != approved.rule().ruleVersion()
                || state.pauseEpoch() != approved.pauseEpoch() || state.status() != approved.rule().status()
                || state.executorId() != approved.rule().executorId()
                || requireVisibleMembers(id, actorId) != approved.rule().visibleMembers()
                || !basis.references(id).equals(approved.taskReferences())) {
            throw RulePreviewBasis.changed();
        }
        requireAiFresh(expiresAt);
        clusters.delete(id);
    }

    private AiRule aiRule(Current current, Version version, int visibleMembers, boolean includeRule) {
        boolean hasShell = !RuleEvaluator.shellChecks(version.rule()).isEmpty();
        return new AiRule(current.clusterId(), version.name(), hasShell ? null : version.description(), current.ruleVersion(),
                current.executorId(), current.status(), version.schedule(), visibleMembers, hasShell,
                includeRule && !hasShell ? version.rule() : null);
    }

    private List<String> memberIds(long clusterId) {
        return jdbc.queryForList("SELECT agent_id FROM cluster_agent WHERE cluster_id=?", String.class, clusterId);
    }

    private int visibleMembers(long clusterId, Set<String> visible) {
        return (int) memberIds(clusterId).stream().filter(visible::contains).count();
    }

    private int requireVisibleMembers(long clusterId, long actorId) {
        var members = memberIds(clusterId);
        if (!basis.visibleHostIds(actorId).containsAll(members)) {
            throw conflict("RULE_DELETE_SCOPE_INCOMPLETE", "Use the manual cluster controls to review this deletion");
        }
        return members.size();
    }

    private Version requireAiEditable(Current current, long actorId) {
        Version version = version(current);
        requireObservational(version.rule());
        if (actorId != current.executorId() || current.status() != RuleStatus.ENABLED) throw aiManualEditor();
        return version;
    }

    private static void requireObservational(RuleNode rule) {
        if (rule.operator() != null) {
            rule.conditions().forEach(RuleService::requireObservational);
            return;
        }
        switch (rule.type()) {
            case UBUNTU, MYSQL_SYSTEM_PACKAGE, TAG -> { }
            default -> throw aiManualEditor();
        }
    }

    private static BusinessException aiManualEditor() {
        return conflict("RULE_MANUAL_EDITOR_REQUIRED",
                "Use the manual rule editor for unsupported conditions, paused rules, executor changes, or custom field changes");
    }

    private static void requireAiFresh(Instant expiresAt) {
        if (!now().isBefore(expiresAt)) {
            throw conflict("RULE_PREVIEW_EXPIRED", "The rule approval has expired");
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview(long clusterId, long actorId) {
        users.requireActive(actorId);
        long revision = requireRevision(clusterId, false);
        Current state = current(clusterId);
        Version version = version(state);
        List<String> pins = rules.pinnedAgentIds(clusterId);
        List<String> visiblePins = pins.isEmpty() ? List.of()
                : pins.stream().filter(basis.visibleHostIds(actorId)::contains).sorted().toList();
        return new Overview(clusterId, version.name(), version.description(), version.rule(), state.ruleVersion(),
                state.executorId(), state.status(), state.reason(), version.schedule(), version.autoAddFieldValues(),
                revision, state.nextRefreshAt(),
                BatchView.from(rules.activeBatch(clusterId, state.ruleVersion(), state.pauseEpoch())),
                BatchView.from(rules.latestSuccessfulBatch(clusterId)), visiblePins);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<BatchView> batches(long clusterId, long actorId, int page, int size) {
        users.requireActive(actorId);
        current(clusterId);
        validatePage(page, size);
        return rules.batches(clusterId, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<HostResult> batchHosts(long clusterId, long batchId, long actorId, int page, int size) {
        users.requireActive(actorId);
        current(clusterId);
        validatePage(page, size);
        Batch batch = batch(clusterId, batchId);
        // Targets accumulated during synchronization are private work state; only applied results are receipts.
        if (batch.status() != BatchStatus.APPLIED) return new Page<>(List.of(), page, size, 0);
        return rules.batchHosts(batchId, page, size);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BatchId refresh(long clusterId, long actorId) {
        return enqueue(clusterId, actorId, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public BatchId retry(long clusterId, long batchId, long actorId) {
        return enqueue(clusterId, actorId, batchId);
    }

    private BatchId enqueue(long clusterId, long actorId, Long retryOf) {
        Current state = lockRule(clusterId, actorId);
        requireEnabled(state);
        lockActors(actorId, state.executorId());
        validateShellAuthority(version(state).rule(), actorId, state.executorId());
        Batch original = retryOf == null ? null : batch(clusterId, retryOf);
        if (original != null) {
            if (original.ruleVersion() != state.ruleVersion()) throw versionChanged();
            if (original.status() != BatchStatus.FAILED) {
                throw conflict("RULE_BATCH_NOT_RETRYABLE", "Only a failed refresh batch can be retried");
            }
        }
        validateDependencies(state);
        Batch active = rules.activeBatch(clusterId, state.ruleVersion(), state.pauseEpoch());
        if (active != null) {
            if (retryOf == null || retryOf.equals(active.retryOfBatchId())) return new BatchId(active.id());
            throw busy();
        }
        return new BatchId(rules.insertBatch(clusterId, state.ruleVersion(), state.pauseEpoch(), state.executorId(),
                retryOf == null ? Trigger.MANUAL : Trigger.RETRY, now(), null, retryOf, actorId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void pause(long clusterId, long actorId) {
        Current state = lockRule(clusterId, actorId);
        lockActors(actorId, actorId);
        if (state.status() == RuleStatus.PAUSED) return;
        rules.updateCurrent(new Current(clusterId, state.ruleVersion(), state.executorId(), RuleStatus.PAUSED,
                "RULE_REFRESH_PAUSED", Math.addExact(state.pauseEpoch(), 1), null));
        rules.finishOpenBatches(clusterId, BatchStatus.CANCELLED, "RULE_REFRESH_PAUSED", now());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void resume(long clusterId, long actorId) {
        Current state = lockRule(clusterId, actorId);
        lockActors(actorId, state.executorId());
        Version version = validateDependencies(state);
        validateShellAuthority(version.rule(), actorId, state.executorId());
        if (state.status() == RuleStatus.ENABLED) return;
        rules.updateCurrent(new Current(clusterId, state.ruleVersion(), state.executorId(), RuleStatus.ENABLED, null,
                state.pauseEpoch(), RuleSchedule.nextAfter(version.schedule(), now())));
    }

    private Current lockRule(long clusterId, long actorId) {
        users.requireActive(actorId);
        requireRevision(clusterId, true);
        return current(clusterId);
    }

    private void validateShellAuthority(RuleNode rule, long actorId, long executor) {
        var checks = RuleEvaluator.shellChecks(rule);
        if (checks.isEmpty()) return;
        if (actorId != executor) {
            throw conflict("SHELL_EXECUTOR_CONFIRMATION_REQUIRED", "The Shell rule must be confirmed by its execution account");
        }
        shell.validateScripts(checks, actorId);
    }

    private Version validateDependencies(Current state) {
        Version version = version(state);
        basis.requireHostScope(state.executorId());
        basis.requireTags(RuleEvaluator.tagIds(version.rule()), true);
        fieldValidation(() -> fields.validateValues(state.clusterId(), version.autoAddFieldValues()));
        return version;
    }

    private void lockActors(long actor, long executor) {
        for (long id : LongStream.of(actor, executor).distinct().sorted().toArray()) {
            if (actorActive(id, true)) continue;
            if (id == actor) throw new BusinessException(403, "Active user account required");
            throw unavailableExecutor();
        }
    }

    private boolean actorActive(long id, boolean lock) {
        try {
            return jdbc.queryForList("SELECT status FROM sys_user WHERE id=?" + (lock ? " FOR UPDATE NOWAIT" : ""),
                    Integer.class, id).equals(List.of(1));
        } catch (DataAccessException failure) {
            if (transientLock(failure)) throw busy();
            throw failure;
        }
    }

    private Current current(long clusterId) {
        Current current = rules.findCurrent(clusterId);
        if (current == null) throw new BusinessException(404, "Cluster rule not found");
        return current;
    }

    private Version version(Current state) {
        return requireCurrentVersion(rules.findVersion(state.clusterId(), state.ruleVersion()));
    }

    private static Version requireCurrentVersion(Version version) {
        if (version == null) throw new IllegalStateException("Current cluster rule version is missing");
        return version;
    }

    private Batch batch(long clusterId, long batchId) {
        Batch batch = rules.findBatch(clusterId, batchId);
        if (batch == null) throw new BusinessException(404, "Cluster refresh batch not found");
        return batch;
    }

    private StoredPreview requirePreview(String id, long actorId, boolean lock) {
        if (id == null || !id.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")) throw missingPreview();
        StoredPreview stored = rules.preview(id, actorId, lock);
        if (stored == null) throw missingPreview();
        return stored;
    }

    private static void requireFresh(StoredPreview stored, Instant now) {
        if (!now.isBefore(stored.view().expiresAt())) {
            throw conflict("RULE_PREVIEW_EXPIRED", "The rule preview has expired");
        }
    }

    private static long executor(Current current, Draft draft, long actorId) {
        return current == null || draft.execution() == Execution.TAKE_OVER ? actorId : current.executorId();
    }

    private static void requireEnabled(Current state) {
        if (state.status() == RuleStatus.ENABLED) return;
        String code = state.reason() == null ? "RULE_REFRESH_PAUSED" : state.reason();
        throw conflict(code, "Refresh cannot start while the rule is paused");
    }

    private static void requireVersion(Draft draft, Current current) {
        if (current != null && draft.baseRuleVersion() != current.ruleVersion()) throw versionChanged();
    }

    private static void validateDraft(Long clusterId, Draft draft) {
        if (draft == null || draft.name() == null || draft.name().isBlank() || draft.name().trim().length() > 128
                || draft.description() != null && draft.description().length() > 512) {
            throw new BusinessException(400, "Invalid cluster name or description");
        }
        if (clusterId == null ? draft.baseRuleVersion() != null || draft.execution() != null
                : draft.baseRuleVersion() == null || draft.baseRuleVersion() <= 0 || draft.execution() == null) {
            throw new BusinessException(400, "Invalid rule draft context");
        }
        if (draft.autoAddFieldValues() != null && draft.autoAddFieldValues().size() > 30) {
            throw conflict("RULE_FIELDS_INVALID", "Too many automatic field values");
        }
        RuleEvaluator.validate(draft.rule());
    }

    private Map<String, Object> validateFields(Long clusterId, Draft draft) {
        if (clusterId != null && draft.customFields() == null) {
            return fieldValidation(() -> stringifyKeys(fields.validateValues(clusterId, defaults(draft))));
        }
        fieldValidation(() -> {
            var definitions = fieldDefinitions(draft);
            var availableIds = new HashSet<Long>();
            if (clusterId != null) fields.listFields(clusterId).forEach(field -> availableIds.add(field.getId()));
            for (var field : definitions.values()) {
                if (field.getId() != null && !availableIds.remove(field.getId())) {
                    throw new BusinessException(400, "Invalid or duplicate cluster custom field id");
                }
            }
            fields.validateDraftFields(definitions, defaults(draft));
            return null;
        });
        return Map.of();
    }

    private Map<String, Object> reconcileFields(long clusterId, Draft draft) {
        return fieldValidation(() -> {
            var definitions = fieldDefinitions(draft);
            fields.reconcile(clusterId, List.copyOf(definitions.values()));
            Map<String, String> keysByLabel = new LinkedHashMap<>();
            definitions.forEach((key, field) -> keysByLabel.put(field.getLabel().trim(), key));
            Map<String, Object> values = new LinkedHashMap<>();
            for (var persisted : fields.listFields(clusterId)) {
                String key = keysByLabel.get(persisted.getLabel());
                if (defaults(draft).containsKey(key)) {
                    values.put(persisted.getId().toString(), defaults(draft).get(key));
                }
            }
            return stringifyKeys(fields.validateValues(clusterId, values));
        });
    }

    private static Map<String, ClusterCustomFieldRequest> fieldDefinitions(Draft draft) {
        Map<String, ClusterCustomFieldRequest> definitions = new LinkedHashMap<>();
        if (draft.customFields() == null) return definitions;
        if (draft.customFields().size() > 30) throw new BusinessException(400, "Too many cluster custom fields");
        for (DraftField input : draft.customFields()) {
            if (input == null || input.key() == null || !input.key().matches("[A-Za-z0-9_-]{1,64}")
                    || input.options() != null && input.options().size() > 50
                    || definitions.containsKey(input.key())) {
                throw new BusinessException(400, "Invalid cluster custom field definition");
            }
            var field = new ClusterCustomFieldRequest();
            field.setId(input.id());
            field.setLabel(input.label());
            field.setType(input.type());
            field.setOptions(input.options());
            field.setRequired(input.required());
            field.setSortOrder(input.sortOrder());
            definitions.put(input.key(), field);
        }
        return definitions;
    }

    private static Map<String, Object> defaults(Draft draft) {
        return draft.autoAddFieldValues() == null ? Map.of() : draft.autoAddFieldValues();
    }

    private static Map<String, Object> stringifyKeys(Map<Long, Object> defaults) {
        Map<String, Object> result = new LinkedHashMap<>();
        defaults.forEach((id, value) -> result.put(id.toString(), value));
        return result;
    }

    private static <T> T fieldValidation(java.util.function.Supplier<T> operation) {
        try {
            return operation.get();
        } catch (BusinessException invalid) {
            if (invalid.getCode() != 400) throw invalid;
            throw conflict("RULE_FIELDS_INVALID", invalid.getMessage());
        }
    }

    private long saveCluster(Long id, long actorId, Draft draft, Instant now) {
        String name = draft.name().trim();
        requireNameAvailable(id, name);
        try {
            if (id == null) {
                return rules.generated("""
                        INSERT INTO cluster (name,description,created_by,created_at,updated_at,membership_revision)
                        VALUES (?,?,?,?,?,1)
                        """, name, draft.description(), actorId, timestamp(now), timestamp(now));
            }
            jdbc.update("UPDATE cluster SET name=?,description=?,updated_at=? WHERE id=?",
                    name, draft.description(), timestamp(now), id);
            return id;
        } catch (DuplicateKeyException conflict) {
            throw nameExists();
        }
    }

    private void requireNameAvailable(Long clusterId, String name) {
        List<Long> used = jdbc.queryForList("SELECT id FROM cluster WHERE name=?", Long.class, name);
        if (!used.isEmpty() && !used.get(0).equals(clusterId)) throw nameExists();
    }

    private long requireRevision(long clusterId, boolean lock) {
        Long revision = revision(clusterId, lock);
        if (revision == null) throw missingCluster();
        return revision;
    }

    private Long revision(long clusterId, boolean lock) {
        var revisions = jdbc.queryForList("SELECT membership_revision FROM cluster WHERE id=?"
                + (lock ? " FOR UPDATE" : ""), Long.class, clusterId);
        if (revisions.isEmpty()) return null;
        Long revision = revisions.get(0);
        if (revision == null || revision <= 0) throw new IllegalStateException("Invalid cluster membership revision");
        return revision;
    }

    static BusinessException conflict(String code, String message) {
        return new BusinessException(409, code, message);
    }

    public static BusinessException busy() {
        return conflict("RULE_BUSY", "The rule is busy; try again");
    }

    public static boolean transientLock(DataAccessException failure) {
        if (failure instanceof PessimisticLockingFailureException) return true;
        if (failure.getCause() instanceof SQLException sql) {
            return sql.getErrorCode() == 3572 || sql.getErrorCode() == 50200;
        }
        return false;
    }

    private static BusinessException nameExists() {
        return conflict("CLUSTER_NAME_EXISTS", "Cluster name already exists");
    }

    private static BusinessException unavailableExecutor() {
        return conflict("RULE_EXECUTOR_UNAVAILABLE", "The rule execution account is unavailable");
    }

    private static BusinessException versionChanged() {
        return conflict("RULE_VERSION_CHANGED", "The current rule version has changed");
    }

    private static BusinessException missingCluster() {
        return new BusinessException(404, "Cluster not found");
    }

    private static BusinessException missingPreview() {
        return new BusinessException(404, "Cluster rule preview not found");
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static void validatePage(int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new BusinessException(400, "Invalid pagination");
    }
}
