import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { EasyShellClient } from "../client.js";
import { EasyShellError } from "../errors.js";
import { pickFields, readOnlyHints, toolResult } from "./result.js";

const versionPath = "/api/v1/system/version";

async function platformVersion(client: EasyShellClient, includeLatest?: boolean) {
  const installed = pickFields(await client.get(versionPath), ["version", "agentVersion"]);
  if (!includeLatest) return installed;

  try {
    const latest = pickFields(await client.get(`${versionPath}/latest`), ["version"]);
    if (typeof latest.version !== "string" || !latest.version) {
      throw new EasyShellError("Unexpected latest version response.", 200, "INVALID_RESPONSE");
    }
    return { ...installed, latest: { available: true, version: latest.version } };
  } catch (error) {
    if (!(error instanceof EasyShellError)) throw error;
    return { ...installed, latest: { available: false, errorCode: error.code, statusCode: error.statusCode } };
  }
}

export function registerPlatformTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "get_platform_version",
    "Read the connected EasyShell Server version and its target Agent version, not the installed version on a host or the MCP package version. Optionally check the official latest stable Server release.",
    { includeLatest: z.boolean().optional().describe("Also ask the Server to look up the official stable release") },
    { ...readOnlyHints, openWorldHint: true },
    ({ includeLatest }) => toolResult(platformVersion(client, includeLatest)),
  );

  server.tool(
    "get_ai_readiness",
    "Read EasyShell's AI readiness, including whether AI, chat, and embeddings are configured and ready. Does not call a model, change configuration, or return credentials.",
    {},
    readOnlyHints,
    () => toolResult(client.get("/api/v1/ai/config/readiness").then(readiness => pickFields(readiness, [
      "aiEnabled", "chatReady", "chatProvider", "chatModel", "embeddingReady", "embeddingProvider", "embeddingModel",
      "sopReady", "missing",
    ]))),
  );
}
