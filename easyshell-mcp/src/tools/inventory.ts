import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { idParam, longIdParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const inventorySources = ["OS", "DPKG", "RPM", "APK", "PACMAN", "SYSTEMD", "PROCESS", "DOCKER", "PODMAN"] as const;
const inventoryKinds = ["OS", "PACKAGE", "SERVICE", "PROCESS", "CONTAINER", "SOFTWARE", "SYSTEM"] as const;

const factKeys: Readonly<Record<string, readonly string[]>> = {
  OS: ["distributionId", "versionId", "distributionLike", "arch"],
  PACKAGES: ["mysqlServerInstalled", "mysqlClientInstalled", "mariadbServerInstalled", "mysqlServerResidualConfig"],
  SERVICES: ["mysqlUnitState", "mariadbUnitState", "mysqlServerRunning"],
  CONTAINERS: ["mysqlPresent", "mysqlCreated", "mysqlRunning", "mariadbPresent", "mariadbCreated", "mariadbRunning"],
};

interface InventorySnapshotView {
  snapshot?: { sections: { items: unknown[] }[] } | null;
  run?: unknown;
}

interface InventoryEntryPage {
  snapshotTaskId?: string | null;
  observedAt?: string | null;
  nextCursor?: string | null;
  entries: { evidence?: unknown }[];
  previousEntries: unknown[];
  coverage: unknown[];
}

interface HostFactsView {
  latestRun?: unknown;
  sections: { code: string; facts?: unknown }[];
}

export function registerInventoryTools(server: McpServer, client: EasyShellClient) {
  const hostId = idParam("The agent/host ID");
  server.registerTool("get_host_inventory_snapshot", {
    description: "Read the latest stored inventory snapshot summary (collection time and per-source coverage) and, separately, the latest or explicitly selected collection receipt. A pending, failed, or unknown receipt does not replace the stored snapshot. This tool never starts collection.",
    inputSchema: {
      hostId,
      taskId: idParam("Optional collection task ID to look up; does not select a historical snapshot").optional(),
    },
    annotations: readOnlyHints,
  }, ({ hostId, taskId }) => toolResult(
    client.get<InventorySnapshotView>(`/api/v1/hosts/${hostId}/inventory/snapshot`, apiQuery({ taskId }))
      .then(view => ({
        ...pickFields(view, ["agentId", "generation"]),
        snapshot: view.snapshot == null ? null : {
          ...pickFields(view.snapshot, ["taskId", "observedAt"]),
          sections: view.snapshot.sections.map(section => ({
            ...pickFields(section, ["source", "state"]),
            itemCount: section.items.length,
          })),
        },
        run: view.run == null ? null : pickFields(view.run, ["taskId", "status"]),
      })),
  ));

  server.registerTool("list_host_inventory_entries", {
    description: "Read a page of stored host inventory entries and separately labeled previous observations. Use the host's current generation and copy nextCursor exactly into afterId for the next page with the same filters. If snapshotTaskId changes, restart pagination.",
    inputSchema: {
      hostId,
      generation: longIdParam("Current host generation from get_host_inventory_snapshot"),
      afterId: z.string().min(1).max(128).optional().describe("Opaque nextCursor from the preceding page"),
      limit: z.number().int().min(1).max(100).default(100).optional(),
      query: z.string().max(512).optional().describe("Case-insensitive inventory search"),
      name: z.string().max(512).optional(),
      version: z.string().max(512).optional(),
      kind: z.enum(inventoryKinds).optional(),
      source: z.enum([...inventorySources, "AI", "HUMAN", "PREVIOUS"]).optional(),
    },
    annotations: readOnlyHints,
  }, ({ hostId, ...query }) => toolResult(
    client.get<InventoryEntryPage>(`/api/v1/hosts/${hostId}/inventory/entries`, apiQuery(query))
      .then(page => ({
        snapshotTaskId: page.snapshotTaskId ?? null,
        observedAt: page.observedAt ?? null,
        nextCursor: page.nextCursor ?? null,
        entries: page.entries.map(entry => ({
          ...pickFields(entry, [
            "id", "kind", "name", "version", "createdOrigin", "updatedOrigin", "revision", "deleted", "rediscovered",
            "confirmed", "observationSource", "observationTaskId", "updatedAt",
          ]),
          evidence: entry.evidence == null ? null : pickFields(entry.evidence, ["sessionId", "taskId"]),
        })),
        previousEntries: page.previousEntries.map(entry => pickFields(entry, [
          "id", "kind", "name", "version", "softwareType", "detectedAt",
        ])),
        coverage: page.coverage.map(source => pickFields(source, ["source", "state", "itemCount"])),
      })),
  ));

  server.registerTool("get_host_classification_facts", {
    description: "Read stored OS, package, service and container evidence used for host classification. Each section has its own observed time, state and reason. An optional runId selects a visible run receipt, not a historical copy of the evidence. Never starts detection.",
    inputSchema: {
      hostId,
      runId: longIdParam("Optional facts run ID").optional(),
    },
    annotations: readOnlyHints,
  }, ({ hostId, runId }) => toolResult(
    client.get<HostFactsView>(`/api/v1/hosts/${hostId}/facts`, apiQuery({ runId }))
      .then(view => ({
        ...pickFields(view, ["agentId", "generation"]),
        latestRun: view.latestRun == null ? null : pickFields(view.latestRun, [
          "runId", "taskId", "status", "reason", "startedAt", "finishedAt",
        ]),
        sections: view.sections.map(section => ({
          ...pickFields(section, ["code", "state", "observedAt", "lastAttemptAt", "reason"]),
          facts: section.facts == null ? null : pickFields(section.facts, Object.hasOwn(factKeys, section.code)
            ? factKeys[section.code] : []),
        })),
      })),
  ));
}
