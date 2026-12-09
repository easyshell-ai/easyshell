package com.easyshell.server.service.inventory;

import com.easyshell.server.ai.model.entity.HostSoftwareInventory;
import com.easyshell.server.ai.repository.HostSoftwareInventoryRepository;
import com.easyshell.server.common.exception.BusinessException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

import static com.easyshell.server.service.inventory.HostInventoryRepository.instant;
import static com.easyshell.server.service.inventory.HostInventoryRepository.now;
import static com.easyshell.server.service.inventory.HostInventoryRepository.time;

/** Mutable asset records are overlays on observed inventory, scoped to one live host generation. */
@Service
public class HostInventoryAssetService {
    private static final int MAX_PAGE = 100;
    private static final int SCAN_SIZE = MAX_PAGE + 1;
    private static final String PREVIOUS_CURSOR = "previous:";
    private static final Pattern ENTRY_ID = Pattern.compile("(os|package|service|process|container|software|system)"
            + ":(?:[a-f0-9]{32}|[a-f0-9]{64})");
    private static final Pattern PROVENANCE_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    private static final String ENTRY_SELECT = """
            SELECT entry_id,revision,kind,name,version_value,detail,created_origin,updated_origin,
                   actor_id,confirmed,deleted,observation_source,observation_task_id,evidence_session_id,
                   evidence_task_id,updated_at
            FROM host_inventory_entry
            """;
    private static final String ENTRIES = ENTRY_SELECT + " WHERE agent_id=? AND generation=?";
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final HostInventoryRepository inventory;
    private final HostSoftwareInventoryRepository previousInventory;

    HostInventoryAssetService(JdbcTemplate jdbc, HostInventoryRepository inventory,
                              HostSoftwareInventoryRepository previousInventory) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.inventory = inventory;
        this.previousInventory = previousInventory;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page page(String agentId, long generation, long actorId, String afterId, int limit) {
        return page(agentId, generation, actorId, afterId, limit, Search.ALL);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page page(String agentId, long generation, long actorId, String afterId, int limit, Search search) {
        inventory.requireHost(agentId, generation, actorId, false);
        if (limit < 1 || limit > MAX_PAGE) throw new BusinessException(400, "Inventory page size must be 1–100");
        return pageCurrent(agentId, generation, inventory.latest(agentId, generation), afterId, limit, search);
    }

    /** Read the exact revision a scoped caller is about to present for confirmation. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Entry readEntry(String agentId, long generation, long actorId, String id, long revision) {
        inventory.requireHost(agentId, generation, actorId, false);
        return requireCurrent(agentId, generation, id, revision).presented();
    }

    Page pageCurrent(String agentId, long generation, HostInventoryRepository.Observation observed,
                      String afterId, int limit) {
        return pageCurrent(agentId, generation, observed, afterId, limit, Search.ALL);
    }

    private Page pageCurrent(String agentId, long generation, HostInventoryRepository.Observation observed,
                             String afterId, int limit, Search search) {
        boolean continuingPrevious = afterId != null && afterId.startsWith(PREVIOUS_CURSOR);
        long previousAfter = continuingPrevious ? previousCursor(afterId) : 0;
        if (!continuingPrevious && afterId != null) requireEntryId(afterId);
        var current = continuingPrevious || search.source() == FilterSource.PREVIOUS ? List.<Entry>of()
                : matchingCurrent(agentId, generation, observed, afterId, limit + 1, search);
        var previous = current.size() > limit || (search.source() != null && search.source() != FilterSource.PREVIOUS)
                ? List.<PreviousEntry>of() : matchingPrevious(agentId, previousAfter, limit + 1 - current.size(), search);
        var entries = current.stream().limit(limit).toList();
        var previousEntries = previous.stream().limit(limit - entries.size()).toList();
        String next = null;
        if (current.size() + previous.size() > limit) {
            next = previousEntries.isEmpty() ? entries.get(entries.size() - 1).id()
                    : PREVIOUS_CURSOR + previousEntries.get(previousEntries.size() - 1).id();
        }
        var snapshot = observed == null ? null : observed.snapshot();
        List<Coverage> coverage = snapshot == null ? List.of() : snapshot.sections().stream()
                .map(section -> new Coverage(section.source(), section.state(), section.items().size())).toList();
        return new Page(entries, previousEntries, coverage, snapshot == null ? null : snapshot.taskId(),
                snapshot == null ? null : snapshot.observedAt(), next);
    }

    private List<Entry> matchingCurrent(String agentId, long generation, HostInventoryRepository.Observation observed,
                                        String afterId, int max, Search search) {
        var automatic = automaticEntries(agentId, generation, observed);
        var found = new ArrayList<Entry>();
        String bound = afterId == null ? "" : afterId;
        while (found.size() < max) {
            var curated = jdbc.query(ENTRIES + " AND entry_id>? ORDER BY entry_id LIMIT ?",
                    HostInventoryAssetService::mapEntry, agentId, generation, bound, SCAN_SIZE);
            boolean exhausted = curated.size() < SCAN_SIZE;
            var segment = automatic.tailMap(bound, false);
            if (!exhausted) {
                bound = curated.get(curated.size() - 1).id();
                segment = segment.headMap(bound, true);
            }
            // Apply predicates to the displayed record after joining edits to observations.
            // An edited row suppresses its original values even when the edit doesn't match.
            var merged = new TreeMap<>(segment);
            for (var entry : curated) merged.merge(entry.id(), entry, (observation, stored) -> present(stored, observation));
            merged.values().stream().filter(search::matches).limit(max - found.size()).forEach(found::add);
            if (exhausted) break;
        }
        return found;
    }

    private List<PreviousEntry> matchingPrevious(String agentId, long afterId, int max, Search search) {
        var found = new ArrayList<PreviousEntry>();
        while (found.size() < max) {
            var batch = previousInventory.findByAgentIdAndIdGreaterThanOrderByIdAsc(agentId, afterId, PageRequest.of(0, SCAN_SIZE));
            batch.stream().map(PreviousEntry::from).filter(search::matches).limit(max - found.size()).forEach(found::add);
            if (batch.size() < SCAN_SIZE) break;
            afterId = batch.get(batch.size() - 1).getId();
        }
        return found;
    }

    private static long previousCursor(String value) {
        try {
            long id = Long.parseLong(value.substring(PREVIOUS_CURSOR.length()));
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // Invalid or out-of-range cursor.
        }
        throw new BusinessException(400, "Invalid inventory cursor");
    }

    /**
     * The trusted AI caller verifies the selected host and that the successful Shell task belongs
     * to the active chat session before passing its provenance. IDs are audit metadata only.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry create(String agentId, long generation, long actorId, Origin origin, EntryInput input,
                        Evidence evidence) {
        inventory.requireHost(agentId, generation, actorId, true);
        requireOrigin(origin, evidence, true);
        var values = validate(input);
        var matches = matchingIdentity(agentId, generation, values);
        if (matches.size() == 1 && !matches.get(0).deleted() && values.equals(values(matches.get(0)))) {
            return matches.get(0);
        }
        if (!matches.isEmpty()) throw existingIdentity();
        String id = typedId(values.kind(), UUID.randomUUID().toString().replace("-", ""));
        var record = new Entry(id, values.kind(), values.name(), values.version(), values.detail(), origin, origin,
                1, false, false, origin == Origin.HUMAN, null, null, evidence, actorId, instant(now()));
        save(agentId, generation, "CREATE", null, record, false);
        return record;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry update(String agentId, long generation, long actorId, Origin origin, String id,
                        long expectedRevision, EntryInput input, Evidence evidence) {
        return update(agentId, generation, actorId, origin, id, expectedRevision, input, evidence, false);
    }

    /** The trusted chat caller sets approval only after confirming this exact entry revision and edit. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry update(String agentId, long generation, long actorId, Origin origin, String id,
                        long expectedRevision, EntryInput input, Evidence evidence, boolean confirmedByHumanInChat) {
        inventory.requireHost(agentId, generation, actorId, true);
        requireOrigin(origin, evidence, true);
        var values = validate(input);
        var current = requireCurrent(agentId, generation, id, expectedRevision);
        requireEditable(origin, current.presented(), confirmedByHumanInChat);
        if (current.presented().kind() != values.kind()) {
            throw new BusinessException(400, "Inventory entry kind cannot be changed");
        }
        if (current.presented().deleted()) throw staleEntry();
        if (!nameKey(values.name()).equals(nameKey(current.presented().name()))
                && matchingIdentity(agentId, generation, values).stream().anyMatch(entry -> !id.equals(entry.id()))) {
            throw existingIdentity();
        }
        return change(agentId, generation, actorId, origin, current, "UPDATE", values, false, evidence,
                confirmedByHumanInChat);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry delete(String agentId, long generation, long actorId, Origin origin, String id,
                        long expectedRevision, Evidence evidence) {
        return delete(agentId, generation, actorId, origin, id, expectedRevision, evidence, false);
    }

    /** The trusted chat caller sets approval only after confirming deletion of this exact entry revision. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry delete(String agentId, long generation, long actorId, Origin origin, String id,
                        long expectedRevision, Evidence evidence, boolean confirmedByHumanInChat) {
        inventory.requireHost(agentId, generation, actorId, true);
        requireOrigin(origin, evidence, false);
        var current = requireCurrent(agentId, generation, id, expectedRevision);
        requireEditable(origin, current.presented(), confirmedByHumanInChat);
        if (current.presented().deleted()) return current.presented();
        if (origin == Origin.AI && !confirmedByHumanInChat) {
            throw new BusinessException(409, "INVENTORY_HUMAN_REVIEW_REQUIRED", "Inventory deletion requires confirmation");
        }
        return change(agentId, generation, actorId, origin, current, "DELETE", values(current.presented()),
                true, evidence, confirmedByHumanInChat);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Entry restore(String agentId, long generation, long actorId, String id, long expectedRevision) {
        inventory.requireHost(agentId, generation, actorId, true);
        var current = requireCurrent(agentId, generation, id, expectedRevision);
        if (!current.presented().deleted()) return current.presented();
        return change(agentId, generation, actorId, Origin.HUMAN, current, "RESTORE", values(current.presented()),
                false, null, false);
    }

    private Current requireCurrent(String agentId, long generation, String id, long revision) {
        requireEntryId(id);
        var stored = jdbc.query(ENTRIES + " AND entry_id=?", HostInventoryAssetService::mapEntry, agentId, generation, id)
                .stream().filter(entry -> id.equals(entry.id())).findFirst().orElse(null);
        var observation = stored == null || stored.observationSource() != null
                ? automaticEntries(agentId, generation, inventory.latest(agentId, generation)).get(id) : null;
        var current = stored == null ? observation : present(stored, observation);
        if (current == null || current.revision() != revision) throw staleEntry();
        return new Current(stored, current);
    }

    private List<Entry> matchingIdentity(String agentId, long generation, EntryInput values) {
        String normalized = normalizedName(values.name());
        String key = hash(normalized);
        var automatic = automaticEntries(agentId, generation, inventory.latest(agentId, generation));
        var matchingObserved = automatic.values().stream()
                .filter(entry -> entry.kind() == values.kind() && normalizedName(entry.name()).equals(normalized))
                .toList();
        var curated = jdbc.query(ENTRIES + " AND kind=? AND name_key=? ORDER BY entry_id LIMIT 2",
                HostInventoryAssetService::mapEntry, agentId, generation, values.kind().name(), key);
        var matches = new TreeMap<String, Entry>();
        if (!matchingObserved.isEmpty()) {
            var persistedIds = named.queryForList("""
                            SELECT entry_id FROM host_inventory_entry
                            WHERE agent_id=:agentId AND generation=:generation AND entry_id IN (:ids)
                            """,
                    Map.of("agentId", agentId, "generation", generation,
                            "ids", matchingObserved.stream().map(Entry::id).toList()), String.class);
            var shadowed = Set.copyOf(persistedIds);
            matchingObserved.stream().filter(entry -> !shadowed.contains(entry.id())).limit(2)
                    .forEach(entry -> matches.put(entry.id(), entry));
        }
        curated.forEach(entry -> matches.putIfAbsent(entry.id(), present(entry, automatic.get(entry.id()))));
        return matches.values().stream().limit(2).toList();
    }

    private Entry change(String agentId, long generation, long actorId, Origin origin, Current current,
                         String action, EntryInput values, boolean deleted, Evidence evidence, boolean chatApproved) {
        var before = current.presented();
        var after = new Entry(before.id(), before.kind(), values.name(), values.version(), values.detail(),
                before.createdOrigin(), origin, Math.addExact(before.revision(), 1), deleted, false,
                before.confirmed() || origin == Origin.HUMAN, before.observationSource(), before.observationTaskId(),
                evidence, actorId, instant(now()));
        save(agentId, generation, action, current, after, origin == Origin.AI && chatApproved);
        return after;
    }

    private void save(String agentId, long generation, String action, Current current, Entry entry, boolean chatApproved) {
        var evidence = entry.evidence();
        var updatedAt = LocalDateTime.ofInstant(entry.updatedAt(), ZoneId.systemDefault());
        // The identity lock serializes first edits of automatic entries. The persisted update
        // also checks the exact row revision so a stale caller cannot replace a newer edit.
        int affected;
        if (current == null || current.stored() == null) {
            affected = jdbc.update("""
                    INSERT INTO host_inventory_entry (kind,name,name_key,version_value,detail,created_origin,updated_origin,
                        revision,deleted,confirmed,observation_source,observation_task_id,evidence_session_id,
                        evidence_task_id,actor_id,updated_at,agent_id,generation,entry_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, entry.kind().name(), entry.name(), nameKey(entry.name()), entry.version(), entry.detail(), entry.createdOrigin().name(),
                    entry.updatedOrigin().name(), entry.revision(), entry.deleted(), entry.confirmed(),
                    code(entry.observationSource()), entry.observationTaskId(), evidence == null ? null : evidence.sessionId(),
                    evidence == null ? null : evidence.taskId(), entry.actorId(), updatedAt, agentId, generation, entry.id());
        } else {
            affected = jdbc.update("""
                    UPDATE host_inventory_entry SET name=?,name_key=?,version_value=?,detail=?,updated_origin=?,revision=?,
                        deleted=?,confirmed=?,observation_task_id=?,evidence_session_id=?,evidence_task_id=?,actor_id=?,updated_at=?
                    WHERE agent_id=? AND generation=? AND entry_id=? AND revision=?
                    """, entry.name(), nameKey(entry.name()), entry.version(), entry.detail(), entry.updatedOrigin().name(),
                    entry.revision(), entry.deleted(), entry.confirmed(), entry.observationTaskId(),
                    evidence == null ? null : evidence.sessionId(), evidence == null ? null : evidence.taskId(),
                    entry.actorId(), updatedAt, agentId, generation, entry.id(), current.stored().revision());
        }
        if (affected != 1) throw staleEntry();
        jdbc.update("""
                INSERT INTO host_inventory_entry_audit
                    (agent_id,generation,entry_id,revision,action,actor_id,origin,chat_approved,changed_at,before_json,after_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, agentId, generation, entry.id(), entry.revision(), action, entry.actorId(),
                entry.updatedOrigin().name(), chatApproved, updatedAt, current == null ? null : inventory.encode(current.presented()),
                inventory.encode(entry));
    }

    private static TreeMap<String, Entry> automaticEntries(String agentId, long generation,
                                                           HostInventoryRepository.Observation observed) {
        var entries = new TreeMap<String, Entry>();
        if (observed == null) return entries;
        var snapshot = observed.snapshot();
        for (var section : snapshot.sections()) {
            var kind = kind(section.source());
            for (var item : section.items()) {
                String discriminator = switch (section.source()) {
                    case DPKG, RPM, APK, PROCESS -> item.detail();
                    default -> "";
                };
                String id = typedId(kind, hash(agentId + "\0" + generation + "\0" + section.source() + "\0"
                        + item.name() + "\0" + discriminator));
                // Parallel package versions remain in the raw snapshot. A curated package
                // record follows the package and architecture across upgrades.
                entries.putIfAbsent(id, new Entry(id, kind, item.name(), item.version(), item.detail(),
                        Origin.AUTOMATIC, Origin.AUTOMATIC, observed.revision(), false, false, false,
                        section.source(), snapshot.taskId(), null, null, snapshot.observedAt()));
            }
        }
        return entries;
    }

    private static Entry present(Entry stored, Entry observed) {
        if (observed == null) return stored;
        boolean rediscovered = stored.deleted() && !Objects.equals(stored.observationTaskId(), observed.observationTaskId())
                && observed.updatedAt().isAfter(stored.updatedAt());
        return new Entry(stored.id(), stored.kind(), stored.name(), stored.version(), stored.detail(),
                stored.createdOrigin(), stored.updatedOrigin(), stored.revision(), stored.deleted(), rediscovered,
                stored.confirmed(), stored.observationSource(), observed.observationTaskId(), stored.evidence(),
                stored.actorId(), stored.updatedAt());
    }

    private static Entry mapEntry(ResultSet rs, int row) throws SQLException {
        String source = rs.getString("observation_source");
        String sessionId = rs.getString("evidence_session_id");
        return new Entry(rs.getString("entry_id"), Kind.valueOf(rs.getString("kind")), rs.getString("name"),
                rs.getString("version_value"), rs.getString("detail"), Origin.valueOf(rs.getString("created_origin")),
                Origin.valueOf(rs.getString("updated_origin")), rs.getLong("revision"), rs.getBoolean("deleted"), false,
                rs.getBoolean("confirmed"), source == null ? null : HostInventoryProbe.Source.valueOf(source),
                rs.getString("observation_task_id"), sessionId == null ? null : new Evidence(sessionId, rs.getString("evidence_task_id")),
                rs.getLong("actor_id"), instant(time(rs, "updated_at")));
    }

    private static Kind kind(HostInventoryProbe.Source source) {
        return switch (source) {
            case OS -> Kind.OS;
            case DPKG, RPM, APK, PACMAN -> Kind.PACKAGE;
            case SYSTEMD -> Kind.SERVICE;
            case PROCESS -> Kind.PROCESS;
            case DOCKER, PODMAN -> Kind.CONTAINER;
        };
    }

    private static String typedId(Kind kind, String suffix) {
        return kind.name().toLowerCase(Locale.ROOT) + ":" + suffix;
    }

    private static String nameKey(String name) { return hash(normalizedName(name)); }

    private static String normalizedName(String name) { return name.strip().toLowerCase(Locale.ROOT); }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static String code(HostInventoryProbe.Source source) { return source == null ? null : source.name(); }

    private static EntryInput values(Entry entry) {
        return new EntryInput(entry.kind(), entry.name(), entry.version(), entry.detail());
    }

    private static EntryInput validate(EntryInput input) {
        if (input == null || input.kind() == null) throw new BusinessException(400, "Inventory entry kind is required");
        return new EntryInput(input.kind(), field(input.name(), 160, true), field(input.version(), 192, false),
                field(input.detail(), 512, false));
    }

    private static String field(String input, int maxLength, boolean required) {
        String value = input == null ? "" : input.strip();
        if (value.length() > maxLength || value.codePoints().anyMatch(Character::isISOControl)
                || (required && value.isBlank())) throw new BusinessException(400, "Invalid inventory entry field");
        return value.isBlank() ? null : value;
    }

    private static void requireOrigin(Origin origin, Evidence evidence, boolean taskRequired) {
        if (origin == Origin.HUMAN && evidence == null) return;
        if (origin == Origin.AI && evidence != null && validProvenance(evidence.sessionId())
                && (validProvenance(evidence.taskId()) || (!taskRequired && evidence.taskId() == null))) return;
        throw new BusinessException(400, "Invalid inventory change provenance");
    }

    private static boolean validProvenance(String value) {
        return value != null && PROVENANCE_ID.matcher(value).matches();
    }

    private static void requireEntryId(String id) {
        if (id == null || !ENTRY_ID.matcher(id).matches()) throw new BusinessException(400, "Invalid inventory entry ID");
    }

    private static BusinessException staleEntry() {
        return new BusinessException(409, "INVENTORY_ENTRY_CHANGED", "Inventory entry changed; read its current revision");
    }

    private static BusinessException existingIdentity() {
        return new BusinessException(409, "INVENTORY_ENTRY_EXISTS",
                "An entry with this kind and name already exists. Read its current revision to update or restore it");
    }

    private static void requireEditable(Origin origin, Entry entry, boolean confirmedByHumanInChat) {
        if (origin == Origin.AI && entry.confirmed() && !confirmedByHumanInChat) {
            throw new BusinessException(409, "INVENTORY_HUMAN_REVIEW_REQUIRED", "A human confirmed this inventory entry");
        }
    }

    private record Current(Entry stored, Entry presented) {}

    public enum Kind { OS, PACKAGE, SERVICE, PROCESS, CONTAINER, SOFTWARE, SYSTEM }
    public enum Origin { AUTOMATIC, AI, HUMAN }
    public enum FilterSource { OS, DPKG, RPM, APK, PACMAN, SYSTEMD, PROCESS, DOCKER, PODMAN, AI, HUMAN, PREVIOUS }
    public record Search(String query, String name, String version, Kind kind, FilterSource source) {
        static final Search ALL = new Search(null, null, null, null, null);

        public Search {
            query = searchText(query);
            name = searchText(name);
            version = searchText(version);
        }

        private boolean matches(Entry entry) {
            return (kind == null || kind == entry.kind()) && matchesSource(entry)
                    && contains(entry.name(), name) && contains(entry.version(), version)
                    && (contains(entry.name(), query) || contains(entry.version(), query) || contains(entry.detail(), query));
        }

        private boolean matches(PreviousEntry entry) {
            return (kind == null || kind == entry.kind())
                    && contains(entry.name(), name) && contains(entry.version(), version)
                    && (contains(entry.name(), query) || contains(entry.version(), query) || contains(entry.status(), query)
                        || contains(entry.ports(), query) || contains(Objects.toString(entry.processId(), null), query));
        }

        private boolean matchesSource(Entry entry) {
            if (source == null) return true;
            return switch (source) {
                case AI -> entry.createdOrigin() == Origin.AI || entry.updatedOrigin() == Origin.AI;
                case HUMAN -> entry.createdOrigin() == Origin.HUMAN || entry.updatedOrigin() == Origin.HUMAN;
                default -> entry.observationSource() != null && source.name().equals(entry.observationSource().name());
            };
        }

        private static String searchText(String value) {
            String normalized = field(value, 512, false);
            return normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
        }

        private static boolean contains(String value, String needle) {
            return needle == null || value != null && value.toLowerCase(Locale.ROOT).contains(needle);
        }
    }
    public record EntryInput(Kind kind, String name, String version, String detail) {}
    public record Evidence(String sessionId, String taskId) {}
    public record Entry(String id, Kind kind, String name, String version, String detail, Origin createdOrigin,
                        Origin updatedOrigin, long revision, boolean deleted, boolean rediscovered, boolean confirmed,
                        HostInventoryProbe.Source observationSource, String observationTaskId, Evidence evidence,
                        Long actorId, Instant updatedAt) {}
    public record Coverage(HostInventoryProbe.Source source, HostInventoryProbe.State state, int itemCount) {}
    public record PreviousEntry(String id, Kind kind, String name, String version, String softwareType,
                                Integer processId, String ports, String status, Instant detectedAt) {
        private static PreviousEntry from(HostSoftwareInventory item) {
            boolean docker = Boolean.TRUE.equals(item.getIsDockerContainer());
            Kind kind = docker ? Kind.CONTAINER : "service".equals(item.getSoftwareType()) ? Kind.SERVICE : Kind.SOFTWARE;
            String name = docker && item.getDockerContainerName() != null ? item.getDockerContainerName() : item.getSoftwareName();
            String version = docker && item.getDockerImage() != null ? item.getDockerImage() : item.getSoftwareVersion();
            return new PreviousEntry(item.getId().toString(), kind, name, version, item.getSoftwareType(),
                    docker ? null : item.getProcessId(), docker ? item.getDockerPorts() : item.getListeningPorts(),
                    docker ? item.getDockerContainerStatus() : null, instant(item.getDetectedAt()));
        }
    }
    public record Page(List<Entry> entries, List<PreviousEntry> previousEntries, List<Coverage> coverage, String snapshotTaskId, Instant observedAt,
                       String nextCursor) {}
}
