import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { chatRequestId, idParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { toMcpError } from "../errors.js";

type AiChatParams = {
  message: string;
  sessionId?: string;
  targetAgentIds?: string[];
  skipPlanning?: boolean;
  requestId?: string;
};

export function registerAiChatTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "ai_chat",
    "Send a message to EasyShell chat and return its answer or current run status. If it is waiting for input or approval, open the session in EasyShell.",
    {
      message: z
        .string()
        .describe(
          "Natural language instruction, e.g. 'Check disk usage on all production hosts'"
        ),
      sessionId: idParam("Session ID for conversation continuity").optional(),
      targetAgentIds: z.array(idParam("Host ID")).optional().describe("Limit execution to specific hosts"),
      skipPlanning: z
        .boolean()
        .default(false)
        .optional()
        .describe("Skip the planning phase for simple commands"),
      requestId: chatRequestId,
    },
    async ({ message, sessionId, targetAgentIds, skipPlanning, requestId }: AiChatParams) => {
      try {
        const result = await client.chat({
          message,
          sessionId,
          targetAgentIds,
          skipPlanning,
        }, requestId);

        return {
          content: [{ type: "text" as const, text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        return toMcpError(error);
      }
    }
  );
}
