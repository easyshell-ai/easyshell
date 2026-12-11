import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { EasyShellError, toMcpError } from "../errors.js";
import { longIdParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const maxSeriesPoints = 5000;
// This release interprets timestamps as server-local wall time even if an offset is supplied.
const localTimestamp = z.iso.datetime({ local: true })
  .regex(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?$/)
  .optional()
  .describe("ISO 8601 timestamp in the server's local time, with seconds and without a UTC offset");

function timestampKey(value: string): string {
  const [seconds, fraction = ""] = value.split(".");
  return `${seconds}.${fraction.padEnd(9, "0")}`;
}

export function registerMonitorProbeTools(server: McpServer, client: EasyShellClient) {
  const probeId = longIdParam("The monitor probe ID");
  server.registerTool("get_monitor_summary", {
    description: "Read counts of recorded monitor probes and their current health and alert states.",
    inputSchema: {},
    annotations: readOnlyHints,
  }, () => toolResult(
    client.get("/api/v1/monitor/summary")
      .then(summary => pickFields(summary, ["total", "enabled", "healthy", "failing", "alerting"])),
  ));

  server.registerTool("list_monitor_probes", {
    description: "List probe identities, types, schedules and last recorded statuses without configuration, scripts or target addresses. A probe without a last status has no recorded outcome.",
    inputSchema: {},
    annotations: readOnlyHints,
  }, () => toolResult(
    client.get<{ lastStatus?: string | null }[]>("/api/v1/monitor/probes")
      .then(probes => probes.map(probe => ({
        ...pickFields(probe, [
          "id", "name", "kind", "enabled", "intervalSeconds", "timeoutSeconds", "nextRunAt", "lastRunAt",
          "targetAgentId", "targetGeneration", "alertState",
        ]),
        lastStatus: probe.lastStatus ?? null,
      }))),
  ));

  server.registerTool("list_monitor_probe_runs", {
    description: "Read recent recorded runs of one monitor probe, newest first. Returns status, timing and error codes without raw output. Does not run the probe.",
    inputSchema: { probeId, limit: z.number().int().min(1).max(100).default(50).optional() },
    annotations: readOnlyHints,
  }, ({ probeId, limit }) => toolResult(
    client.get<unknown[]>(`/api/v1/monitor/probes/${probeId}/runs`, apiQuery({ limit }))
      .then(runs => runs.map(run => pickFields(run, [
        "id", "status", "startedAt", "finishedAt", "durationMs", "errorCode",
      ]))),
  ));

  server.registerTool("get_monitor_probe_series", {
    description: "Read recorded numeric metric points in chronological order, optionally filtered by metric and a server-local time window (default 24 hours). When limitReached is true, narrow the window for potentially omitted points. Does not run the probe.",
    inputSchema: {
      probeId,
      metric: z.string().trim().min(1).max(128).optional().describe("Exact metric key, for example latency_ms"),
      from: localTimestamp,
      to: localTimestamp,
    },
    annotations: readOnlyHints,
  }, ({ probeId, from, to, metric }) => {
    if (from !== undefined && to !== undefined && timestampKey(from) > timestampKey(to)) {
      return toMcpError(new EasyShellError("from must not be after to.", 400, "INVALID_INPUT"));
    }
    return toolResult(
      client.get<{ value?: number | null }[]>(
        `/api/v1/monitor/probes/${probeId}/series`, apiQuery({ metric, from, to }),
      ).then(points => ({
        limitReached: points.length >= maxSeriesPoints,
        points: points.map(point => ({
          ...pickFields(point, ["runId", "metricKey", "unit", "recordedAt"]),
          value: point.value ?? null,
        })),
      })),
    );
  });
}
