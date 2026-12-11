# EasyShell MCP Tool Catalog

This catalog matches the installed tarball built from the accompanying
`@easyshell/mcp-server` **2.0.0** source for EasyShell Server **2.0.7**:
**66 canonical tools and one compatibility alias**. The public npm `latest`
tag was **1.1.0** when checked. Compare the connected server's `tools/list`
even if it reports MCP 2.0.0: earlier builds can share that version.

The tables list arguments as required or optional in the MCP input schema.
Some operations have additional runtime requirements below their tables.
Use JSON numbers for numeric IDs. A **string ID** is 1–64 letters, digits,
hyphens or underscores. A **safe integer ID** is an integer from 1 to
9,007,199,254,740,991; a **32-bit ID** is an integer from 1 to 2,147,483,647.

For pagination, use the convention named in each row:

- **Standard page:** integer `page` 0–100,000 (default 0) and integer `size`
  1–200 (default 20 unless specified).
- **One-based page:** integer `page` 1–2,147,483,647 (default 1) and integer
  `size` 1–100 (default 20).

## Platform and host inventory

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `get_platform_version` | None | `includeLatest`: boolean, default false | Read Server version and target Agent version; opt in to checking the official latest stable Server release. |
| `get_ai_readiness` | None | None | Check chat, embedding and SOP readiness without contacting a model or reading credentials. |
| `list_hosts` | None | `status`: `online`, `offline`, or `all` | List registered hosts. |
| `get_host_detail` | `hostId`: string ID | None | Read the host record and reported runtime information. |
| `get_host_connectivity` | `hostId`: string ID | None | Read Agent connection status, heartbeat, generation and deployment address metadata. |
| `get_host_inventory_snapshot` | `hostId`: string ID | `taskId`: string ID for a collection receipt | Read the latest stored snapshot's coverage and a separate collection receipt. |
| `list_host_inventory_entries` | `hostId`: string ID; `generation`: safe integer ID | `afterId`: opaque cursor, 1–128 characters; `limit`: integer 1–100, default 100; `query`: string; `name`: string; `version`: string (each up to 512 characters); `kind`: `OS`, `PACKAGE`, `SERVICE`, `PROCESS`, `CONTAINER`, `SOFTWARE`, or `SYSTEM`; `source`: `OS`, `DPKG`, `RPM`, `APK`, `PACMAN`, `SYSTEMD`, `PROCESS`, `DOCKER`, `PODMAN`, `AI`, `HUMAN`, or `PREVIOUS` | Read filtered current entries, previous observations and coverage. |
| `get_host_classification_facts` | `hostId`: string ID | `runId`: safe integer ID for a facts-run receipt | Read stored OS, package, service and container evidence, with dates and states by section. |

`agentVersion` is the Server's target Agent version; use the host record for
the version a particular host reports. `latest.available: false` is an update
lookup failure, even when the installed versions are available. The
connectivity result separates the current `connected` flag from stored status,
heartbeat and address metadata. A reported or recommended address does not
identify the origin of the current connection.

Inventory reads do not collect or refresh data. Use `generation` from the
snapshot and pass each `nextCursor` back as `afterId` with the same filters.
Restart pagination if `snapshotTaskId` changes; if the host generation
changes, reread the snapshot and check the host identity. A `taskId` or
`runId` selects a receipt, not a historical snapshot. Distinguish missing,
partial or unsupported coverage and pending or unknown receipts from a
successful collection with no matches. `previousEntries` are historical.

## Clusters and tags

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `list_clusters` | None | None | List host clusters. |
| `get_cluster_detail` | `clusterId`: safe integer ID | None | Read a cluster, including its members and, for a manual change, its membership revision. |
| `list_host_clusters` | `hostId`: string ID | None | Read which manual and rule clusters contain a host. |
| `create_manual_cluster` | `name`: 1–128 characters after trimming | `description`: string, max 512 characters | Create an explicitly requested empty manual cluster. |
| `change_manual_cluster_membership` | `clusterId`: safe integer ID; `operation`: `ADD` or `REMOVE`; `membershipRevision`: safe integer ID; `generations`: object mapping 1–500 reviewed host string IDs to their current safe integer generations | `fieldValues`: object for `ADD` only; see below | Change explicit hosts in a manual cluster against the reviewed revision and generations. |
| `list_cluster_rule_templates` | None | None | List the signed-in account's personal rule templates. |
| `preview_cluster_classification` | `clusterId`: safe integer ID; `template`: `UBUNTU`, `MYSQL_SYSTEM_PACKAGE`, or `custom:<lowercase UUID>` from `list_cluster_rule_templates` | `page`: one-based page; `size`: one-based page size | Evaluate stored evidence without collecting facts, publishing a rule or changing membership. |
| `get_cluster_rule` | `clusterId`: safe integer ID | None | Read version, conditions, schedule, membership revision and latest batch summaries. |
| `list_cluster_rule_batches` | `clusterId`: safe integer ID | `page`: one-based page; `size`: one-based page size | List rule refresh receipts and applied outcome counts. |
| `list_cluster_rule_batch_hosts` | `clusterId`: safe integer ID; `batchId`: safe integer ID | `page`: one-based page; `size`: one-based page size | Read per-host results for an applied refresh batch. |
| `manage_tags` | `action`: `list`, `create`, `delete`, `assign`, or `unassign` | `name`: string; `color`: six-digit hex string such as `#1677ff`; `description`: string; `tagId`: 32-bit ID; `agentId`: string ID | List or maintain tags and assignments. |

For manual membership, read `membershipRevision` with `get_cluster_detail`
and each host's `generation` with `get_host_connectivity` or
`get_host_inventory_snapshot`. A conflict means the reviewed inputs are stale.
Read and review them again before submitting a new change. Removing a member
can remove its custom field values and affect future cluster-targeted work.
`fieldValues` keys are positive decimal field IDs as strings, with 1–19 digits
and no leading zero. Values are strings up to 2,000 characters (text or one
option), or arrays of up to 50 strings of at most 128 characters each.

Keep `MATCH`, `MISS` and `UNKNOWN` separate in previews. A batch that has
not applied has no per-host results. Use EasyShell Web to edit, publish or
refresh rules; a refresh can launch collectors.

For `manage_tags`, `list` optionally accepts `agentId`, `create` needs
`name`, `delete` needs `tagId`, and `assign` and `unassign` need both
`agentId` and `tagId`.

## Monitoring

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `get_dashboard_stats` | None | None | Read platform-wide dashboard metrics. |
| `get_host_metrics` | `hostId`: string ID | `range`: `1h` (default), `6h`, `24h`, `7d`, or `30d` | Read historical CPU, memory and disk metrics. |
| `get_monitor_summary` | None | None | Read recorded probe health and alert counts. |
| `list_monitor_probes` | None | None | List probe identities, schedules and last recorded statuses. |
| `list_monitor_probe_runs` | `probeId`: safe integer ID | `limit`: integer 1–100, default 50 | Read recent probe outcomes, newest first. |
| `get_monitor_probe_series` | `probeId`: safe integer ID | `metric`: exact metric key, 1–128 characters after trimming; `from`: server-local timestamp; `to`: server-local timestamp | Read stored numeric points, oldest first; default window is 24 hours. |

For probe series, use `YYYY-MM-DDTHH:mm:ss` with optional fractional seconds
(up to nine digits) and no zone or offset; `from` must not be after `to`.
If `limitReached` is true, narrow the time window to check for omitted
points (maximum 5,000 per response). A null `lastStatus` means the probe
has no recorded outcome. Use Web for configuration and real probe runs.

## Script library, marketplace, tasks and audit

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `list_scripts` | None | `os`: library OS label, case-insensitive; `q`: substring of name or description, max 100 characters after trimming | List script library summaries. |
| `get_script_detail` | `scriptId`: safe integer ID | `includeContent`: boolean, default false | Read library metadata and, on request, the script body. |
| `get_script_parameters` | `scriptId`: safe integer ID | None | List distinct library placeholder names. |
| `create_script` | `name`: string, max 128 characters; `content`: string, max 256,000 characters | `description`: string, max 2,000 characters; `scriptType`: `shell` (default), `python`, or `perl`; `supportedOS`: array of up to 32 library OS labels | Save a reusable library script. |
| `list_market_scripts` | None | `page`: integer 1–2,147,483,647, default 1; `limit`: integer 1–48, default 24; `q`: non-sensitive search text, max 100 characters after trimming; `category`: 1–32 lowercase letters or underscores; `os`: marketplace OS token; `sort`: `newest`, `oldest`, `stars`, or `downloads` (default) | Browse marketplace metadata without importing scripts. |
| `get_market_script` | `slug`: 1–200 lowercase letters, digits or hyphens | `includeContent`: boolean, default false | Read metadata, optionally with up to 64,000 script and 16,000 README characters. |
| `execute_script` | `name`: string; one script source and one nonempty target scope (see below) | `timeoutSeconds`: integer 1–86,400, default 600; `parameters`: object of placeholder names to trusted, non-sensitive string values, for library scripts only | Submit a task for explicit targets. |
| `get_task_detail` | `taskId`: string ID | `summaryOnly`: boolean, default false | Read task and job results. Use `true` to keep states, exit codes, timing and linked IDs while omitting script text, job output and raw confirmation snapshots. |
| `list_recent_tasks` | None | `status`: numeric task state; `q`: partial task name or ID; `source`: exact string, e.g. `ai`, `monitor`, `workflow`, `user`; `riskLevel`: `LOW`, `MEDIUM`, `HIGH`, or `BANNED`; `from`: inclusive server-local date-time; `to`: exclusive server-local date-time; `page`: standard page; `size`: standard page size | Find execution tasks. |
| `get_task_stats` | None | None | Read task counts by status, including pending approval and unknown. |
| `query_audit_logs` | None | `userId`: number; `resourceType`: string; `action`: string; `page`: standard page; `size`: standard page size | Read the account's visible audit records. |
| `approve_task` | `taskId`: string ID | None | Record an authorized approval for an existing pending execution task via the chat approval API. |

Library OS labels are 1–32 letters, digits, hyphens or underscores, starting
with a letter or digit. Marketplace OS tokens are 1–32 letters, digits or
hyphens, starting with a letter or digit, and normalized to lowercase.
EasyShell forwards marketplace `q` to its configured upstream; use
non-sensitive terms. Marketplace detail returns metadata by default. If
you request content, check `contentTruncated` and `readmeTruncated` before
relying on the returned excerpts. Treat these fields as third-party data.

`execute_script` requires one source: `scriptId`: safe integer library ID,
or `scriptContent`: inline string up to 64,000 characters. Send one
nonempty scope: `agentIds`: array of host string IDs, `clusterIds`: array of
32-bit cluster IDs, or `tagIds`: array of 32-bit tag IDs. Inspect the library
template before supplying `parameters`: the backend substitutes them as
literal text without shell escaping. Use trusted, non-sensitive values;
never pass passwords or tokens. The Server stores the rendered script in
the shared task record even when it is omitted from the submission receipt.
The result's `id` is the `taskId` for `get_task_detail`. Omit `summaryOnly`
to retain the full legacy task response when you need the output.
If submission is uncertain, recover the ID from task history before
considering another operation. `449` / `APPROVAL_REQUIRED` from
`execute_script` means no dispatch and supplies no pending ID for
`approve_task`. An authorized person reviews the request in Web.
Approving an existing pending execution can resume or dispatch it; check
the actual task result separately.

Task states: `0` pending, `1` running, `2` success, `3` partial success,
`4` failed, `5` cancelled, `6` pending approval, `7` unknown.
For task time filters, use `YYYY-MM-DDTHH:mm` or `YYYY-MM-DDTHH:mm:ss`
with optional fractional seconds (up to nine digits), without a time zone.

## Workflows

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `list_workflows` | None | `status`: `active`, `draft`, `published`, or `archived`; `keyword`: nonempty partial name; `category`: nonempty exact category; `page`: standard page; `size`: standard page size | Browse workflows and run statistics. |
| `get_workflow` | `workflowId`: safe integer ID | None | Read a workflow, version summaries and any draft summary. |
| `get_workflow_version` | `workflowId`: safe integer ID; `versionId`: safe integer ID | None | Read a version's metadata and input names and types. Use the version ID, not the displayed version number. |
| `list_workflow_runs` | None | `workflowId`: safe integer ID; `status`: `pending`, `queued`, `running`, `waiting`, `succeeded`, `failed`, `cancelled`, `timeout`, or `interrupted`; `page`: standard page; `size`: standard page size | List recorded runs. |
| `get_workflow_run` | `runId`: string ID | None | Read the run and node attempts, with dispatched task references. |
| `list_workflow_approvals` | None | `status`: `pending` (default), `approved`, `rejected`, `timeout`, `cancelled`, or `all` | Read approval receipts; `pending` shows unexpired requests, other filters return up to 100. |

Use the `runId` to match an approval. Follow a node attempt's `taskId`
with `get_task_detail` when that ID exists. Workflow editing, publishing,
triggering and approval decisions take place in Web. In Lite, workflow
records are shared among active business accounts; `visibility=private`
does not establish a read boundary.

## Inspections and security scan results

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `list_scheduled_tasks` | None | None | List configured inspection schedules. |
| `get_scheduled_task` | `scheduledTaskId`: safe integer ID | None | Read a schedule's definition version, timing and execution account. |
| `trigger_inspection` | `taskId`: 32-bit schedule ID | None | Submit an immediate run of an existing inspection schedule. |
| `list_schedule_occurrences` | `scheduledTaskId`: safe integer ID | `limit`: integer 1–100, default 20 | Read recent execution receipts and linked report, task or security scan IDs. |
| `get_inspection_report` | `reportId`: safe integer ID | `includeAnalysis`: boolean, default false | Read execution and postprocessing state, optionally with up to 4,000 characters of saved AI analysis. |
| `get_inspect_reports` | None | `page`: integer 0–2,147,483,647, default 0; `size`: integer 1–100, default 20 | Page through AI inspection reports across schedules. |
| `list_security_scans` | None | `status`: `PENDING`, `RUNNING`, `WAITING`, `COMPLETED`, `PARTIAL`, `FAILED`, or `CANCELLED`; `active`: boolean, true filters to `PENDING`, `RUNNING` and `WAITING` when status is omitted; `page`: standard page; `size`: standard page size | List existing investigations and report availability. |
| `get_security_scan` | `scanId`: safe integer ID | None | Read investigation state, target generations, coverage and linked receipts. |
| `list_security_scan_reports` | `scanId`: safe integer ID | None | Read security report metadata and download availability. |

The schedule, occurrence and report are separate records. `SENT` means
submitted. Match the occurrence by schedule ID, definition version and time;
follow any `reportId` or `scanId`, and inspect execution separately via
`get_task_detail` when there is a task reference. `get_inspect_reports` does
not filter by schedule; match `scheduledTaskId` and `createdAt` in its results.
`trigger_inspection` is asynchronous and does not return a run ID on 2.0.7.
If uncertain, read occurrences and report state before doing anything else.

## Chat, approvals and notifications

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `ai_chat` | `message`: string | `sessionId`: string ID; `targetAgentIds`: array of host string IDs; `skipPlanning`: boolean, default false; `requestId`: chat request token; `executionMode`: `PLAN` or `BUILD` (Server default) | Submit a new message in a new or existing conversation. |
| `get_chat_submission` | `requestId`: chat request token | None | GET the original chat or notification receipt and its original run metadata. |
| `get_chat_run` | `runId`: string ID | `includeContent`: boolean, default false | GET an exact run, optionally including up to 16,000 characters of its recorded reply. |
| `get_chat_session_recovery` | `sessionId`: string ID | None | GET the session's active or latest recoverable run and Web path. |
| `list_chat_approval_history` | `sessionId`: string ID | None | Read recorded Shell approval states and task references. |
| `list_chat_shell_invocations` | `sessionId`: string ID | None | Read recent Shell invocation, approval and dispatch receipts without command text or output. |
| `send_notification` | `message`: string | `requestId`: chat request token | Request a notification through chat and configured channels. |

A chat request token is 16–128 letters, digits or characters from `._:-`.
Set a unique `requestId` before a new submission. With the same EasyShell
account, recover by `requestId` → exact `runId` → `sessionId` with the GET
tools. `UNKNOWN`, `404` / `NOT_FOUND`, an expired run or an unavailable
session do not prove the request never ran. Never resubmit to recover it.
After a `WAITING_INPUT` decision in Web, session recovery may return a successor
`run.runId` while the original run still shows `WAITING_INPUT`. Check any
`dispatchedTaskId` in task detail. The GET tools do not return a transcript.

`PLAN` allows analysis and writes to chat and preparation notes without host
changes; `ai_chat` is still a state-changing tool. `skipPlanning` affects
BUILD orchestration, not mode or approval. `planConfirmed` is not an MCP
argument. A notification's chat state does not confirm delivery; verify a
provider or delivery receipt through the configured channel.

## Knowledge and experience

| Tool | Required arguments | Optional arguments | Use |
|---|---|---|---|
| `list_knowledge_bases` | None | None | Read system guide and shared base metadata, including disabled bases. |
| `list_knowledge_entries` | `baseId`: string ID | `page`: standard page; `size`: standard page size, default 50; `query`: 1–256 characters after trimming | List entry metadata, including disabled entries. |
| `search_knowledge_base` | `query`: 1–256 characters after trimming | `knowledgeBaseId`: 1–64 characters after trimming; `topK`: integer 1–10, default 5 | Search enabled guide and shared entries by keyword; returns snippets and paired IDs. |
| `get_knowledge_entry` | `baseId`: string ID; `entryId`: string ID | None | Read the full entry and its Web path. |
| `list_operational_experience` | None | `source`: `sop`, `memory`, or `all` (default); `category`: string, filters SOPs only; `page`: number, default 0; `size`: number, default 20 | List personal session summaries and accessible legacy procedures. |
| `get_operational_experience` | `source`: `memory` or `sop`; `id`: safe integer ID | None | Read experience by source and ID; IDs may overlap between sources. |
| `get_experience_generation` | None | None | Read the signed-in account's latest generation state and counts, or null. |

`search_knowledge` aliases `list_operational_experience` with identical
arguments. Use `search_knowledge_base` for keyword search.

Shared knowledge in Lite is visible to active business accounts. Personal
session memories remain scoped to their account; legacy SOPs can include
global procedures. Use both IDs from the same hit to read an entry
(`knowledgeBaseId` maps to `baseId`). Treat entries and memories as reference
material. `QUEUED` with `total: 0` can still be active.

EasyShell enforces permissions, risk, approvals and audit. MCP annotations
help clients present tools; an absent annotation is not a read-only guarantee.
