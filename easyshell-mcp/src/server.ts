import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import type { EasyShellClient } from "./client.js";
import { registerHostTools } from "./tools/host.js";
import { registerScriptTools } from "./tools/script.js";
import { registerTaskTools } from "./tools/task.js";
import { registerClusterTools } from "./tools/cluster.js";
import { registerMonitoringTools } from "./tools/monitoring.js";
import { registerInspectionTools } from "./tools/inspection.js";
import { registerAiChatTools } from "./tools/ai-chat.js";
import { registerAuditTools } from "./tools/audit.js";
import { registerNotificationTools } from "./tools/notification.js";
import { registerTagTools } from "./tools/tag.js";
import { registerKnowledgeTools } from "./tools/knowledge.js";
import { registerWorkflowTools } from "./tools/workflow.js";
import { registerSecurityResultTools } from "./tools/security-results.js";
import { registerInventoryTools } from "./tools/inventory.js";
import { registerClusterRuleTools } from "./tools/cluster-rules.js";
import { registerMonitorProbeTools } from "./tools/monitor-probes.js";
import { registerPlatformTools } from "./tools/platform.js";

/** All transports expose the same tools without owning their registration or credentials. */
export function createToolServer(client: EasyShellClient, version: string): McpServer {
  const server = new McpServer({ name: "easyshell", version });
  registerHostTools(server, client);
  registerScriptTools(server, client);
  registerTaskTools(server, client);
  registerClusterTools(server, client);
  registerMonitoringTools(server, client);
  registerInspectionTools(server, client);
  registerAiChatTools(server, client);
  registerAuditTools(server, client);
  registerNotificationTools(server, client);
  registerTagTools(server, client);
  registerKnowledgeTools(server, client);
  registerWorkflowTools(server, client);
  registerSecurityResultTools(server, client);
  registerInventoryTools(server, client);
  registerClusterRuleTools(server, client);
  registerMonitorProbeTools(server, client);
  registerPlatformTools(server, client);
  return server;
}
