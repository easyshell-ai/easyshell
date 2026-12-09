package com.easyshell.server.ai.tool.scope;

import com.easyshell.server.ai.context.ChatExecutionMode;
import com.easyshell.server.ai.orchestrator.OrchestrationRun;
import com.easyshell.server.ai.orchestrator.PlatformOperationGate;
import com.easyshell.server.ai.resource.ResourceScope;
import com.easyshell.server.ai.security.SensitiveDataFilter;
import com.easyshell.server.ai.tool.HostTagTool;
import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.service.inventory.HostInventoryAssetService;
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

import java.util.Map;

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
            requireMutation();
            if ((entryId == null) != (revision == null) || (revision != null && revision <= 0)) {
                throw new BusinessException(400, "Updates require both an inventory entry ID and its revision.");
            }
            evidence.requireSuccessfulReceipt(context, target, taskId);
            var entry = new EntryInput(kind, name, version, detail);
            var citation = new Evidence(context.sessionId(), taskId);
            if (entryId == null) {
                return output.encode(inventory.create(target.hostId(), target.generation(), context.userId(), Origin.AI, entry, citation));
            }
            var current = inventory.readEntry(target.hostId(), target.generation(), context.userId(), entryId, revision);
            if (!current.confirmed()) {
                return output.encode(inventory.update(target.hostId(), target.generation(), context.userId(),
                        Origin.AI, entryId, revision, entry, citation));
            }
            String proposed = (name == null ? "" : name) + (version == null ? "" : " · " + version)
                    + (detail == null ? "" : " · " + detail);
            return gate.request(run, context.userId(), Map.of("action", "UPDATE_SOFTWARE_INVENTORY_ENTRY",
                    "agentId", target.hostId(), "generation", target.generation(), "entryId", entryId,
                    "revision", revision, "entry", entry, "taskId", taskId),
                    "Update an inventory record", "Replaces fields on a human-confirmed record.",
                    current.name(), Map.of("description", proposed), () -> {
                        requireMutation();
                        return output.encode(inventory.update(target.hostId(), target.generation(), context.userId(),
                                Origin.AI, entryId, revision, entry, citation, true));
                    });
        }

        @Tool(description = "Request deletion of a record from the current host inventory. This never uninstalls software. Wait for the user's confirmation.")
        public String deleteSoftwareInventoryEntry(
                @ToolParam(description = "Entry ID read from the current host inventory") String entryId,
                @ToolParam(description = "Current revision read from the inventory") Long revision) {
            requireMutation();
            if (entryId == null || !entryId.matches("[a-zA-Z0-9:_-]{1,96}") || revision == null || revision <= 0) {
                throw new BusinessException(400, "A current inventory entry ID and revision are required.");
            }
            var current = inventory.readEntry(target.hostId(), target.generation(), context.userId(), entryId, revision);
            return gate.request(run, context.userId(), Map.of(
                    "action", "DELETE_SOFTWARE_INVENTORY_ENTRY", "agentId", target.hostId(),
                    "generation", target.generation(), "entryId", entryId, "revision", revision),
                    "Remove software inventory record", "Removes a record from the inventory. It does not uninstall software.",
                    current.name(), null, () -> {
                        requireMutation();
                        inventory.delete(target.hostId(), target.generation(), context.userId(), Origin.AI,
                                entryId, revision, new Evidence(context.sessionId(), null), true);
                        return "Inventory record removed.";
                    });
        }

        @Tool(description = "Request adding a tag to the selected host. This uses the host tag confirmation card; do not claim success before confirmation.")
        public String requestAddSelectedHostTag(@ToolParam(description = "Host tag name, up to 64 characters") String name) {
            requireMutation();
            if (name == null || name.isBlank() || name.length() > 64 || name.chars().anyMatch(Character::isISOControl)) {
                throw new BusinessException(400, "A valid host tag name is required.");
            }
            return tags.forUser(context.userId(), context.sourceIp())
                    .requestAddHostTag(target.hostId(), name.strip(), target.generation());
        }

        private void requireMutation() {
            if (context.executionMode() != ChatExecutionMode.BUILD || OrchestrationRun.current() != run
                    || !run.matchesInteractiveToolContext(context) || run.isCancelled()) {
                throw new BusinessException(403, "An active Build conversation is required.");
            }
            access.requireBoundReadable(context);
        }
    }
}
