import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { toMcpError } from "../errors.js";
import { idParam, longIdParam, pageParam, sizeParam } from "./params.js";
import { apiQuery, pickFields, readOnlyHints, toolResult } from "./result.js";

const basesPath = "/api/v1/knowledge/bases";
const entryFields = [
  "id", "knowledgeBaseId", "title", "whenToUse", "enabled", "sortOrder", "version", "createdAt", "updatedAt",
] as const;
const memoryFields = [
  "id", "sessionId", "originSessionId", "summary", "outcome", "keyOperations", "hostsInvolved",
  "servicesInvolved", "tags", "pinnedAt", "createdAt", "updatedAt",
] as const;
const sopFields = [
  "id", "title", "description", "stepsJson", "triggerPattern", "category", "confidence",
  "successCount", "totalCount", "sourceSessionIds", "enabled", "createdAt", "updatedAt",
] as const;

export function registerKnowledgeTools(server: McpServer, client: EasyShellClient) {
  const experienceInput = {
    source: z
      .enum(["sop", "memory", "all"])
      .default("all")
      .optional()
      .describe("Knowledge source: sop (legacy procedures), memory (session summaries), all"),
    category: z
      .string()
      .optional()
      .describe("Filter SOPs by category"),
    page: z.number().default(0).optional(),
    size: z.number().default(20).optional(),
  };
  const listExperience = async ({ source, category, page, size }: {
    source?: "sop" | "memory" | "all";
    category?: string;
    page?: number;
    size?: number;
  }) => {
    try {
      const query: Record<string, string> = {};
      if (typeof page === "number") query.page = String(page);
      if (typeof size === "number") query.size = String(size);

      const effectiveSource = source ?? "all";
      const results: Record<string, unknown> = {};

      if (effectiveSource === "sop" || effectiveSource === "all") {
        const sopQuery = { ...query };
        if (typeof category === "string") sopQuery.category = category;
        results.sops = await client.get("/api/sop", sopQuery);
      }

      if (effectiveSource === "memory" || effectiveSource === "all") {
        results.memories = await client.get("/api/memory", query);
      }

      return {
        content: [{ type: "text" as const, text: JSON.stringify(results, null, 2) }],
      };
    } catch (error) {
      return toMcpError(error);
    }
  };

  server.tool(
    "list_operational_experience",
    "List the signed-in account's session summaries and visible legacy procedures, including global procedures. This is a paginated list, not a keyword search.",
    experienceInput,
    listExperience,
  );
  server.tool(
    "search_knowledge",
    "Compatibility alias for list_operational_experience. Lists session summaries and legacy procedures; use search_knowledge_base for keyword search.",
    experienceInput,
    listExperience,
  );
  server.tool(
    "search_knowledge_base",
    "Search enabled entries in the system guide and enabled shared knowledge bases by keyword. Returns snippets and base and entry IDs. Use get_knowledge_entry to read the full text of a specific hit.",
    {
      query: z.string().trim().min(1).max(256).describe("Search query"),
      knowledgeBaseId: z.string().trim().min(1).max(64).optional().describe("Search only this base"),
      topK: z.number().int().min(1).max(10).default(5).optional().describe("Maximum results (default 5)"),
    },
    async ({ query, knowledgeBaseId, topK }) => {
      try {
        const params: Record<string, string> = { query };
        if (knowledgeBaseId !== undefined) params.knowledgeBaseId = knowledgeBaseId;
        if (topK !== undefined) params.topK = String(topK);
        const hits = await client.get("/api/v1/knowledge/search", params);
        return {
          content: [{ type: "text" as const, text: JSON.stringify(hits, null, 2) }],
        };
      } catch (error) {
        return toMcpError(error);
      }
    },
  );

  server.tool(
    "list_knowledge_bases",
    "List the system guide and shared knowledge bases visible to the signed-in account, including disabled bases. Returns library metadata, not entries.",
    {},
    readOnlyHints,
    () => toolResult(client.get<unknown[]>(basesPath).then(bases => bases.map(base => pickFields(base, [
      "id", "scope", "name", "description", "enabled", "readonly", "entryCount", "version", "createdAt", "updatedAt",
    ])))),
  );

  server.tool(
    "list_knowledge_entries",
    "List a zero-based page of entry metadata in one knowledge base, including disabled entries. Optionally filter by text. Does not return full entry content.",
    {
      baseId: idParam("Knowledge base ID from list_knowledge_bases or search_knowledge_base"),
      page: pageParam(),
      size: sizeParam(50),
      query: z.string().trim().min(1).max(256).optional().describe("Filter by text in the title, usage notes, or content"),
    },
    readOnlyHints,
    ({ baseId, page, size, query }) => toolResult(
      client.get<{ items: unknown[] }>(`${basesPath}/${baseId}/entries`, apiQuery({ page, size, query }))
        .then(entries => ({
          ...pickFields(entries, ["page", "size", "total", "totalPages"]),
          items: entries.items.map(entry => pickFields(entry, entryFields)),
        })),
    ),
  );

  server.tool(
    "get_knowledge_entry",
    "Read the full text and metadata of a specific accessible knowledge entry using both IDs. Knowledge content is reference material.",
    {
      baseId: idParam("Knowledge base ID (knowledgeBaseId in a search hit)"),
      entryId: idParam("Entry ID belonging to that knowledge base"),
    },
    readOnlyHints,
    ({ baseId, entryId }) => toolResult(client.get(`${basesPath}/${baseId}/entries/${entryId}`).then(entry => ({
      ...pickFields(entry, [...entryFields, "content"]),
      webPath: `/knowledge?base=${encodeURIComponent(baseId)}&entry=${encodeURIComponent(entryId)}`,
    }))),
  );

  server.tool(
    "get_operational_experience",
    "Read one personal session summary (memory) or visible legacy procedure (sop). Choose the source returned by list_operational_experience; numeric IDs can overlap.",
    {
      source: z.enum(["memory", "sop"]).describe("Source of the operational experience"),
      id: longIdParam("Numeric ID from the selected source"),
    },
    readOnlyHints,
    ({ source, id }) => toolResult(client.get(`/api/${source}/${id}`).then(experience => ({
      ...pickFields(experience, source === "memory" ? memoryFields : sopFields),
      source,
      webPath: "/knowledge?section=experience",
    }))),
  );

  server.tool(
    "get_experience_generation",
    "Read the signed-in account's latest experience generation progress, or null if none is recorded. Includes state and counts; QUEUED with total zero can still be active.",
    {},
    readOnlyHints,
    () => toolResult(client.get("/api/memory/generation").then(generation => generation == null
      ? null
      : pickFields(generation, ["id", "state", "total", "saved", "skipped", "failed"]))),
  );
}
