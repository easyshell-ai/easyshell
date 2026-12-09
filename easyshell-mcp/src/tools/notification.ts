import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { toMcpError } from "../errors.js";
import { chatRequestId } from "./params.js";

export function registerNotificationTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "send_notification",
    "Request a notification through EasyShell chat using configured channels. Returns the chat answer or current run status.",
    {
      message: z.string().describe("Notification message to send"),
      requestId: chatRequestId,
    },
    async ({ message, requestId }: { message: string; requestId?: string }) => {
      try {
        const result = await client.chat({
          message: `Send notification: ${message}`,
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
