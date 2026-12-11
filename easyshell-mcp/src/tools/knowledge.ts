import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { toMcpError } from "../errors.js";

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
    "List the signed-in account's session summaries and legacy procedures. This is a paginated list, not a keyword search.",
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
    "Search the system guide and the signed-in account's enabled personal knowledge bases by keyword. Returns matching snippets and source IDs. Agent-restricted bases are excluded.",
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
}
