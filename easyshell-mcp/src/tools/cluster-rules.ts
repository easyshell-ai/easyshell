import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { longIdParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const pagination = {
  page: z.number().int().min(1).max(2_147_483_647).default(1).optional(),
  size: z.number().int().min(1).max(100).default(20).optional(),
};
const paginationFields = ["page", "size", "total"];
const evidenceFields = ["agentId", "hostname", "generation", "member", "decision", "reason", "source", "observedAt"];

interface Page<Item = unknown> {
  items: Item[];
}

interface RuleNode {
  conditions?: RuleNode[];
  fact?: unknown;
}

interface RuleOverview {
  rule: RuleNode;
  schedule: unknown;
  activeBatch?: BatchSummary | null;
  latestSuccessfulBatch?: BatchSummary | null;
}

interface BatchSummary {
  counts?: unknown;
}

function ruleNode(node: RuleNode): Record<string, unknown> {
  return {
    ...pickFields(node, ["operator", "type", "tagId"]),
    ...(node.conditions && { conditions: node.conditions.map(ruleNode) }),
    ...(node.fact != null && { fact: pickFields(node.fact, ["text", "comparison", "amount"]) }),
  };
}

function batchSummary(batch: BatchSummary) {
  return {
    ...pickFields(batch, [
      "id", "ruleVersion", "trigger", "status", "reason", "queuedAt", "finishedAt", "retryOfBatchId", "membershipRevision",
    ]),
    counts: batch.counts == null ? null : pickFields(batch.counts, ["add", "remove", "retain", "unknown"]),
  };
}

export function registerClusterRuleTools(server: McpServer, client: EasyShellClient) {
  const clusterId = longIdParam("The cluster ID");
  server.registerTool("preview_cluster_classification", {
    description: "Evaluate a built-in classifier or personal template against stored host evidence, without starting detection or changing membership. Read MATCH, MISS and UNKNOWN separately. Page numbers start at 1.",
    inputSchema: {
      clusterId,
      template: z.string()
        .regex(/^(?:UBUNTU|MYSQL_SYSTEM_PACKAGE|custom:[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})$/)
        .describe("UBUNTU, MYSQL_SYSTEM_PACKAGE, or custom:<template ID from list_cluster_rule_templates>"),
      ...pagination,
    },
    annotations: readOnlyHints,
  }, ({ clusterId, ...query }) => toolResult(
    client.get<Page & { counts: unknown }>(`/api/v1/cluster/${clusterId}/classification-preview`, apiQuery(query))
      .then(preview => ({
        ...pickFields(preview, ["template", "evaluatedAt", "membershipRevision", ...paginationFields]),
        counts: pickFields(preview.counts, ["match", "miss", "unknown", "members"]),
        items: preview.items.map(item => pickFields(item, evidenceFields)),
      })),
  ));

  server.registerTool("get_cluster_rule", {
    description: "Read a rule cluster's current version, schedule, observable conditions, membership revision and latest batch summaries. Shell condition type is shown without its script or expected output.",
    inputSchema: { clusterId },
    annotations: readOnlyHints,
  }, ({ clusterId }) => toolResult(
    client.get<RuleOverview>(`/api/v1/cluster/${clusterId}/rule`).then(overview => ({
      ...pickFields(overview, [
        "clusterId", "name", "ruleVersion", "executorId", "status", "reason", "membershipRevision", "nextRefreshAt", "pinnedAgentIds",
      ]),
      rule: ruleNode(overview.rule),
      schedule: pickFields(overview.schedule, ["frequency", "time", "dayOfWeek", "zone"]),
      activeBatch: overview.activeBatch == null ? null : batchSummary(overview.activeBatch),
      latestSuccessfulBatch: overview.latestSuccessfulBatch == null ? null : batchSummary(overview.latestSuccessfulBatch),
    })),
  ));

  server.registerTool("list_cluster_rule_batches", {
    description: "Read a one-based page of rule-cluster refresh batch receipts, including status, timings and applied outcome counts when available.",
    inputSchema: { clusterId, ...pagination },
    annotations: readOnlyHints,
  }, ({ clusterId, ...query }) => toolResult(
    client.get<Page<BatchSummary>>(`/api/v1/cluster/${clusterId}/rule/batches`, apiQuery(query)).then(page => ({
      ...pickFields(page, paginationFields),
      items: page.items.map(batchSummary),
    })),
  ));

  server.registerTool("list_cluster_rule_batch_hosts", {
    description: "Read a one-based page of per-host results for an applied refresh batch. Non-applied batches return no host results; check the batch status before interpreting an empty page.",
    inputSchema: { clusterId, batchId: longIdParam("The refresh batch ID"), ...pagination },
    annotations: readOnlyHints,
  }, ({ clusterId, batchId, ...query }) => toolResult(
    client.get<Page>(`/api/v1/cluster/${clusterId}/rule/batches/${batchId}/hosts`, apiQuery(query)).then(page => ({
      ...pickFields(page, paginationFields),
      items: page.items.map(item => pickFields(item, [...evidenceFields, "fixed", "impact"])),
    })),
  ));

  server.registerTool("list_cluster_rule_templates", {
    description: "List the signed-in user's saved rule templates. Shell condition type is shown without its script or expected output.",
    inputSchema: {},
    annotations: readOnlyHints,
  }, () => toolResult(
    client.get<{ rule: RuleNode }[]>("/api/v1/cluster/rules/templates")
      .then(templates => templates.map(template => ({
        ...pickFields(template, ["id", "name"]),
        rule: ruleNode(template.rule),
      }))),
  ));
}
