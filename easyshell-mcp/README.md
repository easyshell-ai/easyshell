[![Published npm version](https://img.shields.io/npm/v/@easyshell/mcp-server)](https://www.npmjs.com/package/@easyshell/mcp-server)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](./LICENSE)

# EasyShell MCP Server

Model Context Protocol server for EasyShell: inspect host inventory, cluster rules and monitoring, submit scoped script tasks, follow workflow and inspection results, and recover EasyShell chat runs.

## Version and setup

This README documents the accompanying MCP **2.0.0** source and its installed tarball, with the released EasyShell Server **2.0.7** image as the backend compatibility baseline. The public npm `latest` was **1.1.0** when checked and does not provide the documented tool set. Use the accompanying source build or a tarball built from it, then query the connected server's `tools/list`. Earlier builds may also report MCP 2.0.0.

1. Follow the [EasyShell self-hosting instructions](https://github.com/easyshell-ai/easyshell#self-host-on-linux). On a new deployment, use the setup URL (typically `http://localhost:18880/setup`) and the one-time token from `easyshell token` to create your first account. There is no default login. Use the username and password of the account that should run MCP calls.
2. From `easyshell-mcp/`, run `npm ci` and `npm run build` with a [supported development Node.js release](#development). Use the absolute path to the resulting `dist/index.js` in your MCP client. If you already have the local tarball, install it in a persistent directory with `npm install /absolute/path/easyshell-mcp-server-2.0.0.tgz` and point the client to `node_modules/@easyshell/mcp-server/dist/index.js` in that directory.

## Configuration

Set these variables on the **MCP server process**:

| Variable | Description |
|---|---|
| `EASYSHELL_URL` | EasyShell API origin, without `/api` or `/setup`. The default Compose API (`http://127.0.0.1:18080`, configurable with `SERVER_PORT`) is bound to loopback. When the MCP process runs on another machine, use the EasyShell web/API entry behind HTTPS, e.g. `https://easyshell.example.com`. Plain HTTP is accepted only for loopback. |
| `EASYSHELL_USER` | Username of the selected EasyShell account. Set this explicitly; the CLI fallback is only a username and does not create an account. |
| `EASYSHELL_PASS` | Required. Password for the selected EasyShell account. |

## Client configuration

### stdio (default)

For Claude Desktop or Cursor, add this entry to the client's MCP configuration (`claude_desktop_config.json` or `.cursor/mcp.json`). Replace the path and credentials with your own values.

```json
{
  "mcpServers": {
    "easyshell": {
      "command": "node",
      "args": ["/absolute/path/to/easyshell-mcp/dist/index.js"],
      "env": {
        "EASYSHELL_URL": "http://127.0.0.1:18080",
        "EASYSHELL_USER": "<easyshell-username>",
        "EASYSHELL_PASS": "<easyshell-password>"
      }
    }
  }
}
```

For [OpenCode v2](https://opencode.ai/docs/mcp-servers), add a local server in `opencode.json`:

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "servers": {
      "easyshell": {
        "type": "local",
        "command": ["node", "/absolute/path/to/easyshell-mcp/dist/index.js"],
        "protocol": "legacy",
        "environment": {
          "EASYSHELL_URL": "http://127.0.0.1:18080",
          "EASYSHELL_USER": "<easyshell-username>",
          "EASYSHELL_PASS": "{env:EASYSHELL_PASS}"
        }
      }
    }
  }
}
```

Set `EASYSHELL_PASS` in OpenCode's environment and check the connection with `opencode mcp list`.

### Auto-install

Run this in the project whose client config you want to update. Run the CLI from a persistent checkout or local installation: the generated entry references the running Node.js executable and built MCP file.

```bash
read -rsp 'EasyShell password: ' MCP_PASSWORD
printf '\n'
export MCP_PASSWORD
node /absolute/path/to/easyshell-mcp/dist/index.js \
  --install --url http://127.0.0.1:18080 --user '<easyshell-username>'
unset MCP_PASSWORD
```

`--install` requires `MCP_PASSWORD` (preferred) or `--pass`; `--url` and `--user` are optional flags with CLI defaults (`http://localhost:18080` and `easyshell`). The installer updates the first existing config it finds: project `opencode.json`, project `.cursor/mcp.json`, then the platform's Claude Desktop JSON file. If none exists, it creates `opencode.json` in the current directory. It writes the password in the client config with owner-only file permissions where supported; keep the file out of version control. To keep the password outside the file in OpenCode, use the manual configuration above.

### Streamable HTTP and legacy SSE

For local HTTP, start the same build with `--port` and connect a Streamable HTTP client to `http://127.0.0.1:3000/mcp`:

```bash
node /absolute/path/to/easyshell-mcp/dist/index.js --port 3000
```

For remote HTTP, configure the EasyShell connection variables, set `MCP_AUTH_TOKEN` to a private bearer token, and put the listener behind a TLS reverse proxy. For example, for a proxy serving `https://mcp.example.com` and forwarding that Host header:

```bash
MCP_ALLOWED_ORIGINS=https://mcp.example.com \
  node /absolute/path/to/easyshell-mcp/dist/index.js \
  --port 3000 --host 0.0.0.0 --allow-remote
```

Set `Authorization: Bearer <mcp-token>` in the client, including on both legacy SSE endpoints if used. A non-loopback bind requires `--allow-remote` and either `MCP_AUTH_TOKEN` or `--token`. This token grants access to the MCP listener; every request through the listener still uses the configured EasyShell account and its server-side permissions. Use a network boundary so clients reach the HTTP listener through the TLS proxy.

The HTTP listener accepts the configured bind host (with or without the bind port) and hosts named by the exact origins in comma-separated `MCP_ALLOWED_ORIGINS` or `--allowed-origin`. A browser client that sends `Origin` needs its exact page origin on that list. A proxy must pass one of the allowed Host values.

| Endpoint | Method | Protocol |
|---|---|---|
| `/mcp` | POST / GET / DELETE | Streamable HTTP |
| `/sse` | GET | Legacy SSE |
| `/messages?sessionId=<id>` | POST | Legacy SSE message handler |
| `/health` | GET | Listener health only; does not check EasyShell login or API connectivity |

## Tools

This build exposes **67 names: 66 canonical tools and one compatibility alias**.
It keeps all 22 previous names and adds 45. Query `tools/list` for the complete
input schemas and annotations. See the [argument catalog](../easyshell-skill/resources/tool-catalog.md)
and [worked examples](../easyshell-skill/SKILL.md).

| Capability | Tool | Purpose |
|---|---|---|
| Platform | `get_platform_version` | Read running Server and target Agent versions; optionally check the latest stable Server release. |
| Platform | `get_ai_readiness` | Check chat, embedding and SOP readiness without a model call. |
| Hosts | `list_hosts` | List hosts, optionally by status. |
| Hosts | `get_host_detail` | Read a registered host and its reported runtime information. |
| Hosts | `get_host_connectivity` | Compare current connectivity with stored status, heartbeat and address metadata. |
| Inventory | `get_host_inventory_snapshot` | Read the current generation, latest stored snapshot coverage and separate collection receipt. |
| Inventory | `list_host_inventory_entries` | Page through stored entries and previous observations for the current generation. |
| Inventory | `get_host_classification_facts` | Read stored OS, package, service and container evidence. |
| Clusters | `list_clusters` | List clusters. |
| Clusters | `get_cluster_detail` | Read cluster membership, including the revision for manual changes. |
| Clusters | `list_host_clusters` | Read which manual and rule clusters contain a host. |
| Clusters | `create_manual_cluster` | Create an empty manual cluster. |
| Clusters | `change_manual_cluster_membership` | Add or remove specified hosts using the reviewed revision and host generations. |
| Clusters | `list_cluster_rule_templates` | List the account's saved rule templates. |
| Clusters | `preview_cluster_classification` | Evaluate a built-in or personal template against stored evidence. |
| Clusters | `get_cluster_rule` | Read the current rule version, conditions, schedule and batch summaries. |
| Clusters | `list_cluster_rule_batches` | Read refresh batch receipts. |
| Clusters | `list_cluster_rule_batch_hosts` | Read per-host results of an applied refresh batch. |
| Tags | `manage_tags` | List or change host tags and assignments, depending on `action`. |
| Monitoring | `get_dashboard_stats` | Read platform dashboard metrics. |
| Monitoring | `get_host_metrics` | Read historical host resource metrics. |
| Monitoring | `get_monitor_summary` | Read recorded probe health and alert counts. |
| Monitoring | `list_monitor_probes` | List probes and last recorded statuses. |
| Monitoring | `list_monitor_probe_runs` | Read recent recorded probe outcomes. |
| Monitoring | `get_monitor_probe_series` | Read stored numeric probe points. |
| Scripts | `list_scripts` | Browse script library summaries by OS label or text. |
| Scripts | `get_script_detail` | Read library script metadata and optional body. |
| Scripts | `get_script_parameters` | Read a library script's placeholder names. |
| Scripts | `create_script` | Save a reusable library script. |
| Marketplace | `list_market_scripts` | Browse marketplace script metadata. |
| Marketplace | `get_market_script` | Read metadata and, on request, bounded script and README excerpts. |
| Tasks | `execute_script` | Submit one script on one explicit host, cluster or tag scope. |
| Tasks | `get_task_detail` | Read task and per-host job results; use `summaryOnly` for status checks. |
| Tasks | `list_recent_tasks` | Find tasks by status, name or ID, source, risk and creation time. |
| Tasks | `get_task_stats` | Read task counts, including pending approval and unknown. |
| Tasks | `approve_task` | Approve a known pending execution task through the chat approval API. |
| Audit | `query_audit_logs` | Search visible audit records. |
| Workflows | `list_workflows` | Browse workflows and run counts. |
| Workflows | `get_workflow` | Read workflow metadata, version summaries and any draft summary. |
| Workflows | `get_workflow_version` | Read version metadata and declared input names and types. |
| Workflows | `list_workflow_runs` | List recorded workflow runs. |
| Workflows | `get_workflow_run` | Read a run, node attempts and linked execution tasks. |
| Workflows | `list_workflow_approvals` | Read workflow approval receipts. |
| Inspections | `list_scheduled_tasks` | List inspection schedules. |
| Inspections | `get_scheduled_task` | Read a schedule's definition version, timing and execution account. |
| Inspections | `trigger_inspection` | Submit an immediate run of an existing inspection schedule. |
| Inspections | `list_schedule_occurrences` | Read occurrence receipts and linked report, task or scan IDs. |
| Inspections | `get_inspect_reports` | Page through AI inspection reports across schedules. |
| Inspections | `get_inspection_report` | Read a report's status and optional stored analysis. |
| Security results | `list_security_scans` | List recorded investigations and their states. |
| Security results | `get_security_scan` | Read investigation coverage, target generations and linked receipts. |
| Security results | `list_security_scan_reports` | Read existing report metadata and availability. |
| Chat | `ai_chat` | Submit a new message in PLAN or BUILD mode. |
| Chat | `get_chat_submission` | Look up the original chat or notification receipt by request ID. |
| Chat | `get_chat_run` | Read an exact run, with optional recorded assistant reply. |
| Chat | `get_chat_session_recovery` | Read the session's active or latest recoverable run and Web path. |
| Chat | `list_chat_approval_history` | Read recorded Shell approval states and dispatch references. |
| Chat | `list_chat_shell_invocations` | Read recorded Shell invocation, approval and dispatch states. |
| Notifications | `send_notification` | Submit a notification request through EasyShell chat. |
| Knowledge | `list_knowledge_bases` | List system and shared knowledge bases, including disabled bases. |
| Knowledge | `list_knowledge_entries` | List entry metadata, including disabled entries. |
| Knowledge | `search_knowledge_base` | Search enabled entries by keyword. |
| Knowledge | `get_knowledge_entry` | Read one entry using the paired base and entry IDs. |
| Experience | `list_operational_experience` | List personal session memories and visible legacy procedures. |
| Experience | `get_operational_experience` | Read a memory or procedure by source and ID. |
| Experience | `get_experience_generation` | Read the account's latest generation state and counts. |
| Compatibility | `search_knowledge` | Alias for `list_operational_experience`, with the same arguments. |

### Read existing records and use Web for decisions

- **Hosts, clusters and monitoring:** Inventory and rule previews read stored evidence; they do not collect data. Use the inventory generation and opaque cursor to page entries. For manual membership, supply the revision from `get_cluster_detail` and the current generation of every reviewed host. On a revision or generation conflict, reread and review before making another change. Use Web for host lifecycle and SSH, publishing or refreshing rules, and configuring or running real probes.
- **Workflows and inspections:** Link a workflow's version, recorded run, pending approval and node task by ID. Workflow authoring, triggering and approval decisions are in Web. For inspections, distinguish the saved schedule, occurrence and linked report, task or security scan. An occurrence marked `SENT` was submitted; read the linked state to check execution. Security scan tools read existing results; open available reports in Web.
- **Account visibility:** In Lite, workflow records and shared knowledge are visible to active business accounts. A workflow labeled `private` is not an account read boundary. Session memory and durable chat request lookups are scoped to the account; legacy SOPs can include global procedures. HTTP MCP uses its configured EasyShell account for all clients.

### Script execution and approval

`execute_script` requires `name`, exactly one of `scriptId` or `scriptContent`, and exactly one nonempty scope: `agentIds`, `clusterIds`, or `tagIds`. For a library script, use `get_script_detail` with `includeContent: true` to review the template and `get_script_parameters` to identify its placeholders. Use trusted, non-sensitive strings in `parameters`: substitution is literal text without shell escaping. The Server saves the rendered script in the shared task record even when the submission receipt omits it. Do not pass passwords or tokens.

Marketplace reads return metadata by default. EasyShell forwards `q` to its configured marketplace, so use non-sensitive terms. Request `includeContent: true` only to review the script body (up to 64,000 characters) and README (up to 16,000 characters); check the truncation flags. These calls do not import or execute scripts. Treat the returned content as third-party reference material.

Use the returned task ID with `get_task_detail` (`taskId`) and `summaryOnly: true` to check states, exit codes and linked IDs without returning script text, job output or raw confirmation snapshots. Omitting the flag retains the full legacy response. If the result is unknown, look up the original task in recent tasks or Web; there is no MCP idempotency key for `execute_script`. Do not resubmit automatically.

On `449` / `APPROVAL_REQUIRED`, EasyShell did not dispatch the script, and this call does not provide an ID for approval. Review the operation in the EasyShell UI and use its approval flow if available. `approve_task` requires the ID of an existing pending task and an explicit decision by an authorized operator. EasyShell determines role and scope checks, risk policies, approval outcomes, and audit records. MCP tool annotations are advisory UI hints.

### Durable chat and notifications

`ai_chat` and `send_notification` require the EasyShell durable chat runs API. Both accept a `requestId` (16–128 characters using letters, digits, `.`, `_`, `:`, or `-`). Supply a unique ID before the first call to recover even if no response reaches the client; otherwise MCP generates one. Both tools return the ID and the chat answer or latest known run state after waiting up to about 20 seconds.

- `ai_chat` accepts `executionMode: "PLAN"` for analysis without host changes. PLAN still writes conversation data and can write preparation notes. Omission preserves the Server's BUILD default. `skipPlanning` affects BUILD planning; it does not change mode or bypass approvals. Confirm plans in Web; `planConfirmed` is not an MCP argument.
- For an active run, lost response, `UNKNOWN` or a failed status read, use the same EasyShell account and recover with GET tools: `get_chat_submission` (original `requestId`), then `get_chat_run` (exact `runId`) and `get_chat_session_recovery` (`sessionId`). A `404` / `NOT_FOUND`, `UNKNOWN`, missing run or unavailable session is inconclusive. Do not send another submission to recover it.
- For `WAITING_INPUT`, use the recovered `sessionPath` to review the question or approval in Web. After a decision, the session may show a successor run while the original still shows `WAITING_INPUT`. `get_chat_run` with `includeContent: true` reads the stored assistant reply, up to 16,000 characters; open the Web session for the transcript.
- `send_notification` requests an action through chat and configured channels. A chat answer, queued receipt or completed chat run does not confirm external delivery. Use the Web channel settings and verify the actual provider or delivery receipt.

## Development

This build's packaged runtime requires Node.js `>=20`. The locked build and test tools require Node.js `^22.18.0 || ^24.11.0 || >=26.0.0`.

```bash
npm ci
npm run lint
npm run build
npm run test -- --run
npm pack --dry-run
```

The MCP Registry metadata in `server.json` and npm's `mcpName` use `io.github.easyshell-ai/mcp-server`. The manifest targets npm 2.0.0; it is not a listing or a published release. Workflows under `easyshell-mcp/.github/workflows/` do not run as monorepo workflows. Publishing requires a separately configured release workflow or authorized manual release.

[Smithery retired its managed connections and CLI](https://smithery.ai/future). Use stdio or the self-hosted HTTPS endpoint above.

## Links

- Documentation: https://docs.easyshell.ai
- [MCP Registry search](https://registry.modelcontextprotocol.io/?q=io.github.easyshell-ai%2Fmcp-server)
- Discord: https://discord.gg/akQqRgNB6t
- GitHub: https://github.com/easyshell-ai/easyshell
