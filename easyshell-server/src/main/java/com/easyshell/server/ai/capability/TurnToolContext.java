package com.easyshell.server.ai.capability;

import com.easyshell.server.ai.action.BusinessFormTools.Preparation;
import com.easyshell.server.ai.capability.CapabilityRegistry.Entry;
import com.easyshell.server.ai.capability.CapabilityRegistry.Identity;
import com.easyshell.server.ai.capability.SessionToolBindings.Selection;
import com.easyshell.server.ai.context.PlanToolPolicy.Origin;
import com.easyshell.server.ai.extension.SkillChatTool;
import com.easyshell.server.ai.extension.skill.SkillScriptTools;
import com.easyshell.server.ai.security.ChatAdmissionRejection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/** Single subscription, single dispatcher. Discovery only stages entries for the next freeze. */
public final class TurnToolContext {
    private static final List<String> CORE = List.of("askUser", "delegateTask", "notebook", "sessionTodos",
            "toolCatalog", "manageTools", "findFiles", "readFile", "searchKnowledge", "readKnowledgeBlock",
            "webSearch", "fetchUrl", "utilities", "listHosts", "listClusters", "executeScript", "getTaskDetail");
    private static final List<String> TURN_DEFAULTS = List.of("askUser", "delegateTask",
            "searchSiteRecords", "readSiteRecord", "searchKnowledge", "readKnowledgeBlock",
            "listHosts", "listClusters", "executeScript", "getTaskDetail", "webSearch", "fetchUrl",
            "listProjectKnowledge", "saveProjectNote", "saveProjectPlan", "saveProjectTodo", "updateProjectTodo",
            "readSessionTodos", "writeSessionTodos", "toolCatalog", "manageTools");

    /** Keep the serialized shape of prior suspended batches. Durable turns only restore the batch here. */
    public record State(List<Identity> batch, List<Identity> staged, List<Identity> related,
                        int remainingDiscoveries, int misses) {
        public State {
            batch = List.copyOf(batch);
            staged = List.copyOf(staged);
            related = List.copyOf(related);
        }
    }

    private final Map<String, Entry> eligible = new LinkedHashMap<>();
    private final boolean metricOnly;
    private final boolean reviewOnly;
    private final boolean managed;
    private final SessionToolBindings store;
    private final String sessionId;
    private final List<String> initial;
    private final Integer maxTools;
    // The session can retain identities that have no eligible callback on this turn.
    private Map<String, Identity> bindings = new LinkedHashMap<>();
    private long revision;
    private List<Identity> batch = List.of();

    public TurnToolContext(CapabilityRegistry registry, boolean managed, State saved) {
        this(registry, managed, saved, null, null);
    }

    public TurnToolContext(CapabilityRegistry registry, boolean managed, State saved,
                           SessionToolBindings store, String sessionId) {
        this(registry, managed, saved, store, sessionId, null);
    }

    public TurnToolContext(CapabilityRegistry registry, boolean managed, State saved,
                           SessionToolBindings store, String sessionId, Integer maxTools) {
        this(registry, managed, saved, store, sessionId, maxTools, List.of(), List.of());
    }

    /** Called in the transaction that creates the child. Expand only against its own authorized catalog. */
    public static void initializeChild(CapabilityRegistry registry, SessionToolBindings store, String sessionId,
                                       Integer maxTools, List<String> toolIds, List<String> groupIds) {
        var child = registry.copy();
        child.removeOrigins(Origin.SKILL_SCRIPT);
        new TurnToolContext(child, true, null, Objects.requireNonNull(store), sessionId,
                maxTools, toolIds, groupIds).freeze();
    }

    /** Persist only reviewed identities. Discovery is added by the live dispatcher. */
    public static List<Identity> initialSelection(CapabilityRegistry registry) {
        var defaults = new TurnToolContext(registry, true, null);
        return defaults.freeze().identities().stream().filter(i -> i.origin() != Origin.DISCOVERY).toList();
    }

    private TurnToolContext(CapabilityRegistry registry, boolean managed, State saved,
                            SessionToolBindings store, String sessionId, Integer maxTools,
                            List<String> toolIds, List<String> groupIds) {
        this.managed = managed;
        this.maxTools = maxTools;
        this.initial = registry.interactive() ? Stream.concat(CORE.stream(), registry.initialTools().stream())
                .distinct().toList() : TURN_DEFAULTS;
        this.store = managed ? store : null;
        this.sessionId = sessionId;
        metricOnly = registry.metricOnly();
        reviewOnly = registry.reviewOnly();
        if (managed) {
            registry = registry.copy();
            registry.register(Origin.DISCOVERY, new CapabilityDiscoveryTool(this, false), new CapabilityDiscoveryTool(this, true));
        }
        for (var entry : registry.entries()) {
            if (entry.origin() == Origin.SKILL_SCRIPT && this.store == null) continue;
            if (entry.origin() == Origin.BUSINESS_FORM && (!managed || saved != null
                    && !(entry.callback() instanceof Preparation))) continue;
            eligible.put(entry.name(), entry);
            if (!managed) bindings.put(entry.name(), entry.identity());
        }
        if (registry.generationOnly() && (!managed || !registry.interactive()
                || !eligible.keySet().equals(java.util.Set.copyOf(initial)))) {
            throw new IllegalStateException("Incomplete generation catalog");
        }
        if (saved != null) batch = saved.batch();
        if (!managed) return;
        if (registry.reviewedSelection() != null) {
            accept(registry.reviewedSelection());
            return;
        }
        // Spring callback enumeration order is not a stable part of the model contract.
        initial.forEach(this::selectInitial);
        if (this.store == null) {
            eligible.values().stream().filter(entry -> entry.callback() instanceof SkillChatTool skill && skill.selected())
                    .forEach(entry -> bindings.put(entry.name(), entry.identity()));
            eligible.values().stream().filter(entry -> entry.origin() == Origin.MCP)
                    .forEach(entry -> bindings.put(entry.name(), entry.identity()));
            if (saved != null) rebind(saved.staged()).forEach(entry -> bindings.put(entry.name(), entry.identity()));
            return;
        }
        if (!toolIds.isEmpty() || !groupIds.isEmpty()) {
            var selected = new ToolCatalog(eligible).expand(toolIds, groupIds);
            if (selected == null || !eligible.keySet().containsAll(selected)) {
                throw new ChatAdmissionRejection(400, "Unavailable child tool selection");
            }
            selected.forEach(this::selectInitial);
        }
        if (registry.generationOnly() && saved != null) {
            // A missing selection is not permission to initialize a different one on resume.
            accept(Objects.requireNonNull(store.current(sessionId), "Missing generation selection"));
        } else {
            accept(openSelection());
        }
    }

    private void selectInitial(String name) {
        var entry = eligible.get(name);
        if (entry != null && (store == null || entry.origin() != Origin.DISCOVERY)) bindings.put(name, entry.identity());
    }

    private Selection openSelection() {
        if (maxTools != null) {
            int offered = bound(bindings).size();
            // An existing selection may fit even if the defaults would not.
            if (offered > maxTools) {
                var existing = store.current(sessionId);
                if (existing == null) throw new OfferTooLarge(offered, maxTools);
                return existing;
            }
        }
        return store.open(sessionId, List.copyOf(bindings.values()));
    }

    private void accept(Selection current) {
        var committed = new LinkedHashMap<String, Identity>();
        for (var identity : current.tools()) committed.put(identity.capabilityKey(), identity);
        bindings = committed;
        revision = current.revision();
    }

    public List<String> names() {
        return eligible.keySet().stream().sorted().toList();
    }

    public boolean metricOnly() { return metricOnly; }

    public State state() {
        var staged = managed && store == null ? bound(bindings).stream().map(Entry::identity).toList() : List.<Identity>of();
        return new State(batch, staged, List.of(), 0, 0);
    }

    private List<Entry> bound(Map<String, Identity> selection) {
        var entries = rebind(selection.values());
        // Discovery stays available even for an empty initialized row.
        if (store != null) {
            for (var entry : eligible.values()) {
                if (entry.origin() == Origin.DISCOVERY && !entry.identity().equals(selection.get(entry.name()))) {
                    entries.add(entry);
                }
            }
        }
        return entries;
    }

    private List<Entry> rebind(Collection<Identity> saved) {
        var result = new ArrayList<Entry>();
        for (var identity : saved) {
            var entry = eligible.get(identity.capabilityKey());
            if (entry != null && identity.equals(entry.identity())) result.add(entry);
        }
        return result;
    }

    /** Restore only the callbacks of the exact suspended batch. */
    public ToolSnapshot replay() {
        var selected = new LinkedHashMap<Entry, String>();
        rebind(batch).stream().filter(entry -> entry.origin() != Origin.BUSINESS_FORM)
                .filter(entry -> entry.origin() != Origin.SKILL_SCRIPT || entry.identity().equals(bindings.get(entry.name())))
                .forEach(entry -> selected.put(entry, "rebound"));
        return new ToolSnapshot(selected, null);
    }

    public ToolSnapshot freeze() {
        var selected = new LinkedHashMap<Entry, String>();
        for (var entry : bound(bindings)) {
            selected.put(entry, !managed ? "registered" : initial.contains(entry.name()) ? "core" : "selected");
        }
        if (maxTools != null && selected.size() > maxTools) throw new OfferTooLarge(selected.size(), maxTools);
        var snapshot = new ToolSnapshot(selected, revision > 0 ? revision : null);
        batch = snapshot.identities();
        return snapshot;
    }

    public boolean mayPrepareForm() {
        return eligible.values().stream().anyMatch(entry -> entry.callback() instanceof Preparation);
    }

    public static final class OfferTooLarge extends RuntimeException {
        public OfferTooLarge(int offered, int limit) {
            super("This request offers " + offered + " tools. The selected model accepts " + limit
                    + ". Choose a compatible model to adjust the session tools.");
        }
    }

    /** Background reports cannot supply human draft authority. */
    public void withdrawForms() {
        eligible.values().removeIf(entry -> entry.origin() == Origin.BUSINESS_FORM);
    }

    public void withdrawSkillScript() {
        eligible.remove(SkillScriptTools.NAME);
    }

    /** Revocation may subtract from a frozen batch, including on retry. Never rank replacements here. */
    public ToolSnapshot narrow(ToolSnapshot snapshot, boolean retrievalOnly, boolean skillsAvailable) {
        return narrow(snapshot, retrievalOnly, skillsAvailable, () -> false);
    }

    public ToolSnapshot narrow(ToolSnapshot snapshot, boolean retrievalOnly, boolean skillsAvailable,
                               BooleanSupplier scriptAuthorized) {
        // These registries already exclude general-purpose callbacks at registration.
        if (metricOnly || reviewOnly) return snapshot;
        // All form callbacks share the proof of this one original primary. Recheck once per offer.
        boolean lostProof = !retrievalOnly && snapshot.callbacks().stream().filter(Preparation.class::isInstance)
                .map(Preparation.class::cast).findFirst().filter(form -> !form.current()).isPresent();
        boolean lostScript = eligible.containsKey(SkillScriptTools.NAME)
                && (retrievalOnly || !skillsAvailable || !scriptAuthorized.getAsBoolean());
        if (!retrievalOnly && !lostProof && !lostScript && (skillsAvailable || !eligible.containsKey("loadDocumentSkill"))) {
            return snapshot;
        }
        boolean removed = eligible.values().removeIf(entry ->
                lostProof && entry.origin() == Origin.BUSINESS_FORM
                        || lostScript && entry.origin() == Origin.SKILL_SCRIPT
                        || !skillsAvailable && entry.origin() == Origin.DOCUMENT_SKILL
                        || retrievalOnly && !CapabilityRegistry.retrievalRead(entry.origin(), entry.callback()));
        if (!removed) return snapshot;
        var narrowed = remaining(snapshot);
        batch = narrowed.identities();
        return narrowed;
    }

    private ToolSnapshot remaining(ToolSnapshot snapshot) {
        var remaining = new LinkedHashMap<Entry, String>();
        for (var entry : rebind(snapshot.identities())) remaining.put(entry, snapshot.reasons().get(entry.name()));
        return new ToolSnapshot(remaining, snapshot.bindingRevision());
    }

    Map<String, Object> catalog() {
        return catalog(ToolCatalog.Query.FIRST);
    }

    Map<String, Object> catalog(ToolCatalog.Query query) {
        checkFormProof();
        return result(new ToolCatalog(eligible).page(query, bindings));
    }

    Map<String, Object> manage(String operation, List<String> names) {
        return manage(operation, names, List.of());
    }

    Map<String, Object> manage(String operation, List<String> ids, List<String> groupIds) {
        checkFormProof();
        boolean bind = "bind".equals(operation);
        if (!bind && !"unbind".equals(operation)) return result(Map.of("status", "INVALID_OPERATION"));
        if (ids.isEmpty() && groupIds.isEmpty()) return result(Map.of("status", "INVALID_ARGUMENTS"));
        var names = new ToolCatalog(eligible).expand(ids, groupIds);
        if (names == null) return result(Map.of("status", "UNAVAILABLE"));
        var next = new LinkedHashMap<>(bindings);
        for (var name : names) {
            var entry = eligible.get(name);
            if (entry == null || entry.origin() != Origin.MCP && !ToolCatalog.known(name)) {
                return result(Map.of("status", "UNAVAILABLE"));
            }
            if (entry.origin() == Origin.DISCOVERY) {
                if (!bind) return result(Map.of("status", "INVALID_OPERATION"));
                continue;
            }
            var existing = next.get(name);
            if (existing != null && !existing.equals(entry.identity()) && (bind || !ids.contains(name))) {
                return result(Map.of("status", "UNAVAILABLE"));
            }
            if (bind) next.put(name, entry.identity());
            else next.remove(name);
        }
        if (maxTools != null) {
            int offered = bound(next).size();
            if (offered > maxTools) return result(Map.of("status", "NO_CAPACITY", "offered", offered, "maxTools", maxTools));
        }
        String status = "NEXT_STEP";
        if (store == null) {
            bindings = next;
        } else {
            // Even a local no-op must check for a concurrent change to the session.
            long expected = bindings.equals(next) ? revision : revision + 1;
            accept(store.replace(sessionId, revision, List.copyOf(next.values())));
            if (revision != expected || !bindings.equals(next)) status = "CONFLICT";
        }
        return result(Map.of("status", status, "tools", bound(bindings).stream().map(Entry::name).toList()));
    }

    private Map<String, Object> result(Map<String, Object> data) {
        if (store == null) return data;
        var result = new LinkedHashMap<>(data);
        result.put("revision", revision);
        result.put("maxTools", maxTools == null ? "UNKNOWN" : maxTools);
        return result;
    }

    private void checkFormProof() {
        eligible.values().stream().map(Entry::callback).filter(Preparation.class::isInstance)
                .map(Preparation.class::cast).findFirst().filter(form -> !form.current())
                .ifPresent(ignored -> withdrawForms());
    }
}
