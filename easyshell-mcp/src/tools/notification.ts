import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { EasyShellError, toMcpError } from "../errors.js";
import { chatRequestId } from "./params.js";
import { toolResult } from "./result.js";

const channel = z.enum(["telegram", "discord", "dingtalk", "slack", "feishu", "wechat-work"]);
const outcome = z.enum(["DELIVERED", "PUSH_FAILED", "UNKNOWN", "CHANNEL_UNKNOWN", "CHANNEL_NOT_RUNNING",
  "NO_TARGETS", "INVALID_TARGET", "NOT_CONFIGURED", "INVALID_MESSAGE", "AUTH_UNAVAILABLE"]);
const receipt = z.object({ channels: z.array(z.object({
  channel, outcome, partial: z.boolean(), targets: z.record(z.string().regex(/^target-[1-9]\d*$/), outcome),
}).refine(row => {
  const targets = Object.values(row.targets);
  const accepted = targets.includes("DELIVERED");
  if (accepted !== (row.outcome === "DELIVERED")) return false;
  if (row.partial !== (accepted && targets.some(value => value !== "DELIVERED"))) return false;
  if (!accepted && targets.includes("UNKNOWN")) return row.outcome === "UNKNOWN";
  if (!accepted && targets.includes("PUSH_FAILED")) return row.outcome === "PUSH_FAILED";
  return row.outcome !== "PUSH_FAILED";
})).min(1).max(6) });

export function registerNotificationTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "send_notification",
    "Send a message directly to explicit configured channels. DELIVERED means platform acceptance, not human receipt. Recover uncertain sends with lookup and the original requestId; never resend for recovery.",
    {
      action: z.enum(["send", "lookup"]),
      message: z.string().min(1).max(4096).optional().describe("Required for send only"),
      channels: z.array(channel).min(1).max(6).optional().describe("Required for send only"),
      requestId: chatRequestId.unwrap().describe("Choose and retain a unique ID before sending"),
    },
    async ({ action, message, channels, requestId }) => {
      let payload;
      if (action === "send") {
        if (!message?.trim() || !channels) return toMcpError(new EasyShellError("Message and channels required.", 400, "INVALID_REQUEST"));
        payload = { message, channels };
      } else if (message !== undefined || channels !== undefined) {
        return toMcpError(new EasyShellError("Lookup requires only the request ID.", 400, "INVALID_REQUEST"));
      }
      try {
        const result = receipt.parse(await client.notification(requestId, payload));
        const actual = new Set(result.channels.map(row => row.channel));
        if (actual.size !== result.channels.length || (channels && (actual.size !== new Set(channels).size
          || channels.some(name => !actual.has(name))))) throw new Error("Invalid notification scope");
        return toolResult(Promise.resolve({ requestId, ...result }));
      } catch (error) {
        if (error instanceof EasyShellError && error.statusCode >= 400 && error.statusCode < 500
          && ![401, 408].includes(error.statusCode)) {
          return toMcpError(new EasyShellError("Notification request rejected.", error.statusCode, error.code));
        }
        return toolResult(Promise.resolve({ requestId, status: "UNKNOWN" }));
      }
    }
  );
}
