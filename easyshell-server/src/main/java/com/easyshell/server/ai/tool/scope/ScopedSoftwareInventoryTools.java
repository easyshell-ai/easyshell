package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.orchestrator.ToolOutcome.Status;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.HostTagTool;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.inventory.HostInventoryAssetService;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Entry;
import com.easyshell.server.service.inventory.HostInventoryAssetService.EntryInput;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Evidence;
import com.easyshell.server.service.inventory.HostInventoryAssetService.FilterSource;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Kind;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Origin;
import com.easyshell.server.service.inventory.HostInventoryAssetService.Search;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.Objects;

@Component
public final class ScopedSoftwareInventoryTools {
    private final ScopedToolAccess access;
    private final HostInventoryAssetService inventory;
    private final HostTagTool tags;
    private final SoftwareInventoryEvidence evidence;
    private final PlatformOperationGate gate;
    private final ScopedToolOutput output;

    public ScopedSoftwareInventoryTools(ScopedToolAccess access, HostInventoryAssetService inventory, HostTagTool tags,
                                        SoftwareInventoryEvidence evidence, PlatformOperationGate gate,
                                        ObjectMapper mapper, SensitiveDataFilter filter) {
        this.access = access;
        this.inventory = inventory;
        this.tags = tags;
        this.evidence = evidence;
        this.gate = gate;
        this.output = new ScopedToolOutput(mapper, filter);
    }

    public ToolCallback[] callbacks(AiToolContext context, OrchestrationRun run) {
        if (!(context.scope() instanceof AiToolContext.Hosts hosts) || hosts.value().selectedHosts().size() != 1
                || !run.hasEventEmitter() || !run.matchesInteractiveToolContext(context)) {
            return new ToolCallback[0];
        }
        return ToolCallbacks.from(new Bound(context, run, hosts.value().selectedHosts().get(0)));
    }

    public final class Bound {
        private final AiToolContext context;
        private final OrchestrationRun run;
        private final ResourceScope.HostTarget target;

        private Bound(AiToolContext context, OrchestrationRun run, ResourceScope.HostTarget target) {
            this.context = context;
            this.run = run;
            this.target = target;
        }

        @Tool(description = "Search the selected host's stored software inventory and read collection coverage without running Shell."
                + " Filter before pagination. Search by keyword, kind, or source. The previousEntries list contains historical"
                + " software/container observations without editable inventory IDs. Reuse the same filters with nextCursor for more results."
                + " Docker and Podman coverage is limited to the runtime visible to the selected Agent. UNSUPPORTED or FAILED"
                + " does not mean zero containers and does not describe the machine hosting a containerized Agent.")
        public String listSoftwareInventory(
                @ToolParam(description = "Case-insensitive literal substring in name, version or details", required = false) String query,
                @ToolParam(description = "Entry kind: OS, PACKAGE, SERVICE, PROCESS, CONTAINER, SOFTWARE or SYSTEM", required = false) Kind kind,
                @ToolParam(description = "Collection source or provenance: OS, DPKG, RPM, APK, PACMAN, SYSTEMD, PROCESS, DOCKER, PODMAN, AI, HUMAN, PREVIOUS", required = false) FilterSource source,
                @ToolParam(description = "nextCursor from a page with the same filters; omit to start a new search", required = false) String cursor) {
            return access.readBound(context, () -> output.encode(
                    inventory.page(target.hostId(), target.generation(), context.userId(), cursor, 25,
                            new Search(query, null, null, kind, source))));
        }

        @Tool(description = "Create or update a software inventory record for the selected host. This records AI observations, not an installation."
                + " Use a successful Shell receipt from this chat. Updates require the entry ID and its current revision.")
        public String saveSoftwareInventoryEntry(
                @ToolParam(description = "Existing entry ID. Omit to create.", required = false) String entryId,
                @ToolParam(description = "Current revision. Required only to update.", required = false) Long revision,
                @ToolParam(description = "Software inventory kind: OS, PACKAGE, SERVICE, PROCESS, CONTAINER, SOFTWARE, or SYSTEM") Kind kind,
                @ToolParam(description = "Software or system record name") String name,
                @ToolParam(description = "Observed version", required = false) String version,
                @ToolParam(description = "Bounded factual observation, including whether installed or running if known",
                        required = false) String detail,
                @ToolParam(description = "Successful Shell task ID from this chat") String taskId) {
            if ((entryId == null) != (revision == null) || (revision != null && revision <= 0)) {
                return reject();
            }
            Entry current;
            try {
                requireMutation("saveSoftwareInventoryEntry");
                evidence.requireSuccessfulReceipt(context, target, taskId);
                current = entryId == null ? null : requireCurrent(entryId, revision);
            } catch (RuntimeException unavailable) {
                return reject();
            }
            var entry = new EntryInput(kind, name, version, detail);
            var citation = new Evidence(context.sessionId(), taskId);
            if (current == null || !current.confirmed()) {
                ServerToolInvocation.admitted();
                return apply(current, entry, citation, false);
            }
            String proposed = (name == null ? "" : name) + (version == null ? "" : " · " + version)
                    + (detail == null ? "" : " · " + detail);
            return gate.request(run, context.userId(), Map.of("action", "UPDATE_SOFTWARE_INVENTORY_ENTRY",
                    "agentId", target.hostId(), "generation", target.generation(), "entryId", entryId,
                    "revision", revision, "entry", entry, "taskId", taskId),
                    current.name(), Map.of("description", proposed), () -> {
                        try {
                            requireMutation("saveSoftwareInventoryEntry");
                            evidence.requireSuccessfulReceipt(context, target, taskId);
                        } catch (RuntimeException unavailable) {
                            return reject();
                        }
                        return apply(current, entry, citation, true);
                    });
        }

        @Tool(description = "Request deletion of a record from the current host inventory. This never uninstalls software. Wait for the user's confirmation.")
        public String deleteSoftwareInventoryEntry(
                @ToolParam(description = "Entry ID read from the current host inventory") String entryId,
                @ToolParam(description = "Current revision read from the inventory") Long revision) {
            if (entryId == null || !entryId.matches("[a-zA-Z0-9:_-]{1,96}") || revision == null || revision <= 0) {
                return reject();
            }
            Entry current;
            try {
                requireMutation("deleteSoftwareInventoryEntry");
                current = requireCurrent(entryId, revision);
            } catch (RuntimeException unavailable) {
                return reject();
            }
            return gate.request(run, context.userId(), Map.of(
                    "action", "DELETE_SOFTWARE_INVENTORY_ENTRY", "agentId", target.hostId(),
                    "generation", target.generation(), "entryId", entryId, "revision", revision),
                    current.name(), null, () -> {
                        try {
                            requireMutation("deleteSoftwareInventoryEntry");
                        } catch (RuntimeException unavailable) {
                            return reject();
                        }
                        return apply(current, null, new Evidence(context.sessionId(), null), true);
                    });
        }

        private Entry requireCurrent(String id, long revision) {
            Entry entry = inventory.readEntry(target.hostId(), target.generation(), context.userId(), id, revision);
            if (!id.equals(entry.id()) || revision != entry.revision() || entry.deleted()) {
                throw BusinessException.coded(409, "INVENTORY_ENTRY_CHANGED");
            }
            return entry;
        }

        private String apply(Entry before, EntryInput input, Evidence citation, boolean reviewed) {
            try {
                if (before == null) {
                    // Create may return an existing observation, indistinguishable from a new insert.
                    return output.encode(inventory.create(target.hostId(), target.generation(), context.userId(),
                            Origin.AI, input, citation));
                }
                boolean delete = input == null;
                Entry saved;
                if (delete) {
                    saved = inventory.delete(target.hostId(), target.generation(), context.userId(), Origin.AI,
                            before.id(), before.revision(), citation, reviewed);
                } else if (reviewed) {
                    saved = inventory.update(target.hostId(), target.generation(), context.userId(), Origin.AI,
                            before.id(), before.revision(), input, citation, true);
                } else {
                    saved = inventory.update(target.hostId(), target.generation(), context.userId(), Origin.AI,
                            before.id(), before.revision(), input, citation);
                }
                if (TransactionSynchronizationManager.isActualTransactionActive()
                        || !matches(before, saved, input, citation)) return "INVENTORY_WRITE_UNCERTAIN";
                String code = delete ? "INVENTORY_ENTRY_DELETED" : "INVENTORY_ENTRY_UPDATED";
                ServerToolInvocation.report(Status.SUCCEEDED, code);
                if (delete) return code;
                try {
                    return output.encode(saved);
                } catch (RuntimeException unavailable) {
                    return code;
                }
            } catch (RuntimeException uncertain) {
                return "INVENTORY_WRITE_UNCERTAIN";
            }
        }

        private boolean matches(Entry before, Entry saved, EntryInput input, Evidence citation) {
            if (saved == null || !before.id().equals(saved.id()) || saved.revision() != Math.incrementExact(before.revision())
                    || saved.kind() != before.kind() || saved.updatedOrigin() != Origin.AI
                    || !context.userId().equals(saved.actorId()) || !citation.equals(saved.evidence())) return false;
            if (input == null) return saved.deleted();
            return !saved.deleted() && saved.kind() == input.kind() && Objects.equals(saved.name(), normalized(input.name()))
                    && Objects.equals(saved.version(), normalized(input.version()))
                    && Objects.equals(saved.detail(), normalized(input.detail()));
        }

        private static String normalized(String value) {
            return value == null || value.isBlank() ? null : value.strip();
        }

        private String reject() {
            ServerToolInvocation.report(run.isCancelled() ? Status.CANCELLED : Status.REJECTED, "INVENTORY_WRITE_DENIED");
            return "INVENTORY_WRITE_DENIED";
        }

        @Tool(description = "Request adding a tag to the selected host. This uses the host tag confirmation card; do not claim success before confirmation.")
        public String requestAddSelectedHostTag(@ToolParam(description = "Host tag name, up to 64 characters") String name) {
            try {
                requireMutation("requestAddSelectedHostTag");
            } catch (RuntimeException unavailable) {
                return reject();
            }
            if (name == null || name.isBlank() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) return reject();
            return tags.forUser(context.userId(), context.sourceIp())
                    .requestAddHostTag(target.hostId(), name.strip(), target.generation());
        }

        private void requireMutation(String tool) {
            var invocation = ServerToolInvocation.current();
            if (context.executionMode() != ChatExecutionMode.BUILD || OrchestrationRun.current() != run
                    || (invocation != null && (!context.equals(invocation.context()) || !tool.equals(invocation.toolName())))
                    || !run.matchesInteractiveToolContext(context) || run.isCancelled()) {
                throw new BusinessException(403, "An active Build conversation is required.");
            }
            access.requireBoundReadable(context);
        }
    }
}
