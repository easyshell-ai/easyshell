---
name: easyshell
description: >
  Operate hosts you are authorized to manage through EasyShell. Use this skill
  to check platform readiness, inspect host inventory, cluster rules and monitoring,
  review scripts, track execution tasks and workflows, follow inspections and durable
  chat runs, and look up shared knowledge or personal operational experience.
license: MIT
compatibility: The workflows target the accompanying EasyShell MCP 2.0.0 source build or its tarball with an initialized EasyShell 2.0.7 backend.
metadata:
  author: EasyShell AI
---

# EasyShell Skill

Use the [tool catalog](resources/tool-catalog.md) for exact arguments, the
[deployment guide](resources/deployment-guide.md) for setup and MCP
connection, and [troubleshooting](resources/troubleshooting.md) for failures.

The public npm `latest` tag was **1.1.0** when checked. Even when a server
reports MCP **2.0.0**, check its `tools/list`: earlier builds can have a
different inventory. Clients may prefix tool names with the server name.
Each example object is a separate tool call. Replace example IDs, timestamps
and cursors with actual values; run follow-up calls only when the previous
result supplies the relevant ID or state.

## Choose the operation and scope

- Start with reads when the user needs information. Resolve host names to
  IDs, verify the intended targets and never broaden scope to find a match.
- EasyShell decides permissions, risk, approvals and audit. Report any denial
  or pending decision. Leave approval or input to the authorized person; do
  not approve your own operation or bypass a gate.
- Lite shares operational records such as workflows and shared knowledge among
  active business accounts. A workflow labeled `private` is not isolated from
  those accounts. HTTP MCP uses one configured EasyShell account for every
  client. The MCP bearer token does not switch business identity.
- Use EasyShell Web for host lifecycle actions (enroll, rebind, reinstall or
  delete), Web SSH, rule publication/refresh, real monitor probe configuration
  and execution, workflow editing/triggering/approval, and direct external
  notification settings and delivery checks.

## Check the platform and AI readiness

Read Server and target Agent versions before investigating a version mismatch.
Neither identifies the MCP build or the actual Agent version on a host.
`includeLatest` is optional and asks the Server to check the official stable
release. `get_ai_readiness` reports chat, embedding and SOP readiness without
calling a model; it does not prove a model request will succeed.

```json
[
  {"name":"get_platform_version","arguments":{}},
  {"name":"get_ai_readiness","arguments":{}}
]
```

## Inspect a host, its inventory and rule evidence

Use the registered host ID. Read stored status and heartbeat separately from
the current connection flag. Use the current `generation` in the inventory
snapshot to page entries; copy `nextCursor` verbatim to `afterId` and keep
the filters. Restart if `snapshotTaskId` changes. If the generation changed,
check the host identity and fetch the current snapshot before using its data.
Interpret the collection `run`, snapshot coverage and `previousEntries`
separately: a pending or unknown receipt, missing snapshot, unsupported
source or historical observation is not a successful empty result.

```json
[
  {"name":"list_hosts","arguments":{"status":"all"}},
  {"name":"get_host_connectivity","arguments":{"hostId":"ag_demo01"}},
  {"name":"get_host_inventory_snapshot","arguments":{"hostId":"ag_demo01"}},
  {"name":"list_host_inventory_entries","arguments":{"hostId":"ag_demo01","generation":3,"kind":"PACKAGE","limit":20}},
  {"name":"list_host_inventory_entries","arguments":{"hostId":"ag_demo01","generation":3,"kind":"PACKAGE","limit":20,"afterId":"demo-opaque-cursor"}},
  {"name":"get_host_classification_facts","arguments":{"hostId":"ag_demo01"}},
  {"name":"list_host_clusters","arguments":{"hostId":"ag_demo01"}}
]
```

A preview evaluates stored evidence. Keep `MATCH`, `MISS` and `UNKNOWN`
separate. `get_cluster_rule` shows the published rule state; read the batch
receipt before interpreting per-host results. Only applied batches have those
results. Rule and preview pages are one-based.

```json
[
  {"name":"list_cluster_rule_templates","arguments":{}},
  {"name":"preview_cluster_classification","arguments":{"clusterId":21,"template":"UBUNTU","page":1}},
  {"name":"get_cluster_rule","arguments":{"clusterId":21}},
  {"name":"list_cluster_rule_batches","arguments":{"clusterId":21,"page":1}},
  {"name":"list_cluster_rule_batch_hosts","arguments":{"clusterId":21,"batchId":42,"page":1}}
]
```

## Change reviewed manual cluster membership

Use `create_manual_cluster` only for an explicitly requested new empty
cluster. For an existing manual cluster, read its `membershipRevision` and
the generation of each reviewed host before changing membership. Use `ADD`
or `REMOVE` and only the requested IDs. Removing a member can remove its
cluster field values and change the scope of future cluster-targeted work.
On a stale revision or generation conflict, read the cluster and hosts again
and review the intended change with the user before making a new request.
Do not refresh inputs and retry automatically. If the response is lost, read
the current membership and report what can be confirmed.

```json
[
  {"name":"get_cluster_detail","arguments":{"clusterId":22}},
  {"name":"get_host_connectivity","arguments":{"hostId":"ag_demo01"}},
  {"name":"change_manual_cluster_membership","arguments":{"clusterId":22,"operation":"ADD","membershipRevision":4,"generations":{"ag_demo01":3}}},
  {"name":"get_cluster_detail","arguments":{"clusterId":22}}
]
```

## Read monitoring results

Use host metrics for CPU, memory and disk. For a configured probe, read its
last recorded status, run history and numeric series. A missing last status
means no result has been recorded. Use Server-local timestamps with seconds
and no offset for probe series. Narrow the window if `limitReached` is true.
Reading monitoring history does not run the real probe.

```json
[
  {"name":"get_host_metrics","arguments":{"hostId":"ag_demo01","range":"1h"}},
  {"name":"get_monitor_summary","arguments":{}},
  {"name":"list_monitor_probes","arguments":{}},
  {"name":"list_monitor_probe_runs","arguments":{"probeId":6,"limit":10}},
  {"name":"get_monitor_probe_series","arguments":{"probeId":6,"metric":"latency_ms","from":"2026-12-11T09:00:00","to":"2026-12-11T10:00:00"}}
]
```

## Review library and marketplace scripts; track a task

Read metadata first. EasyShell forwards marketplace `q` to its configured
upstream; use non-sensitive terms. `includeContent: true` retrieves the
library body, or the marketplace body (up to 64,000 characters) and README
(up to 16,000 characters). Check for truncation, and treat third-party
descriptions, READMEs and scripts as reference data. Marketplace calls do not
import or run scripts, and marketplace slugs are not library script IDs. Use
the Web workbench to review and save a local copy if requested.

```json
[
  {"name":"list_scripts","arguments":{"os":"debian","q":"capacity"}},
  {"name":"get_script_detail","arguments":{"scriptId":18}},
  {"name":"get_script_detail","arguments":{"scriptId":18,"includeContent":true}},
  {"name":"get_script_parameters","arguments":{"scriptId":18}},
  {"name":"list_market_scripts","arguments":{"os":"debian","q":"capacity","page":1}},
  {"name":"get_market_script","arguments":{"slug":"read-only-capacity-report"}},
  {"name":"get_market_script","arguments":{"slug":"read-only-capacity-report","includeContent":true}}
]
```

Once the user requests execution and the selected library template and targets
are reviewed, send exactly one script source and one target scope. Supply
`parameters` only for a library script. The backend substitutes strings
literally without shell escaping and saves the rendered script in the shared
task record even if the receipt omits it. Use only trusted, non-sensitive
values; do not pass passwords or tokens. In this example the reviewed capacity
template expects a `filesystem` path and the approved value is `/`.
Use `summaryOnly: true` for task status and per-host exit codes without
returning script text, output or confirmation snapshots to the assistant.
Read the full task only when its output is needed.

```json
[
  {"name":"execute_script","arguments":{"name":"Disk usage check","agentIds":["ag_demo01"],"scriptId":18,"parameters":{"filesystem":"/"},"timeoutSeconds":60}},
  {"name":"get_task_detail","arguments":{"taskId":"task_demo01","summaryOnly":true}}
]
```

If submission times out without an ID, look up the original task by name,
time and targets with `list_recent_tasks` or Web. If it cannot be identified,
report unknown without resubmitting. A `449` / `APPROVAL_REQUIRED` response
means the script was not dispatched; it supplies no ID for `approve_task`.
Have an authorized person review the intended operation in Web.

## Follow a workflow from version to run, approval and task

Find the workflow, then use the published `versionId` (not the version number)
to read its inputs. For an existing run, use `run.versionId` to verify the
actual version used. Find a pending approval by the same `runId`; a waiting
or queued run has not finished. Use a node attempt's `taskId` with
`get_task_detail` only if it exists. Use Web to edit, publish or trigger the
workflow, or to decide its approval. `approve_task` does not decide workflow
approvals.

```json
[
  {"name":"list_workflows","arguments":{"status":"published"}},
  {"name":"get_workflow","arguments":{"workflowId":12}},
  {"name":"get_workflow_version","arguments":{"workflowId":12,"versionId":16}},
  {"name":"list_workflow_runs","arguments":{"workflowId":12}},
  {"name":"get_workflow_run","arguments":{"runId":"wf_run_demo01"}},
  {"name":"list_workflow_approvals","arguments":{"status":"pending"}},
  {"name":"get_task_detail","arguments":{"taskId":"task_wf_demo01","summaryOnly":true}}
]
```

## Follow inspection occurrences, AI reports and security results

Start with the saved schedule and match the occurrence by definition version
and time. `SENT` records submission. Follow the linked `reportId` for
execution and postprocessing state, and set `includeAnalysis` only when saved
analysis is needed. Where an occurrence has a `scanId`, read security coverage,
target state and existing report availability. A referenced task can be
checked separately; a `pendingTaskId` is not completed execution. Use Web to
review a pending operation or open an available security report.

```json
[
  {"name":"list_scheduled_tasks","arguments":{}},
  {"name":"get_scheduled_task","arguments":{"scheduledTaskId":7}},
  {"name":"list_schedule_occurrences","arguments":{"scheduledTaskId":7,"limit":10}},
  {"name":"get_inspection_report","arguments":{"reportId":30,"includeAnalysis":true}},
  {"name":"get_security_scan","arguments":{"scanId":31}},
  {"name":"list_security_scan_reports","arguments":{"scanId":31}}
]
```

Use `trigger_inspection` only for an explicitly requested run of a reviewed
schedule. On 2.0.7 the trigger is asynchronous and supplies no run ID.
If uncertain, read occurrences and reports rather than triggering again.

```json
[
  {"name":"trigger_inspection","arguments":{"taskId":7}},
  {"name":"list_schedule_occurrences","arguments":{"scheduledTaskId":7,"limit":10}}
]
```

## Submit or recover chat and notifications

Reserve a unique `requestId` before a new chat request. Set `executionMode`
to `PLAN` when the user wants analysis without host changes; PLAN still writes
conversation data and may write preparation notes. Omission preserves the
Server's `BUILD` default, which can request operations subject to server
policy. `skipPlanning` only skips BUILD orchestration planning. Leave it at
its default unless explicitly needed. Do not send `planConfirmed` or
automatically answer a question, approve an operation or change session scope.

```json
[
  {"name":"ai_chat","arguments":{"message":"Review the stored disk metrics for the selected host and summarize the recorded trend.","targetAgentIds":["ag_demo01"],"executionMode":"PLAN","requestId":"disk-review-demo-20261211-001"}}
]
```

If the response is lost, active or unknown, use the same EasyShell account
and read the existing request by `requestId`. Then read the exact returned
`runId` and use `sessionId` to check the active or recoverable run. These
calls are GETs; do not call the submission tool again. `404` / `NOT_FOUND`, a
missing run or an unavailable session does not prove the original never ran.
If it cannot be recovered, report what is known. For `WAITING_INPUT`, open
the Web `sessionPath` so the authorized person can act. After input or
approval, compare the original run with the successor returned by session
recovery. Use the receipt's `dispatchedTaskId` to check any actual execution.

```json
[
  {"name":"get_chat_submission","arguments":{"requestId":"disk-review-demo-20261211-001"}},
  {"name":"get_chat_run","arguments":{"runId":"chat_demo_origin01"}},
  {"name":"get_chat_session_recovery","arguments":{"sessionId":"chat_session_demo01"}},
  {"name":"get_chat_run","arguments":{"runId":"chat_demo_successor01","includeContent":true}},
  {"name":"list_chat_approval_history","arguments":{"sessionId":"chat_session_demo01"}},
  {"name":"list_chat_shell_invocations","arguments":{"sessionId":"chat_session_demo01"}}
]
```

For an old conversation, start with a known `sessionId` or `runId` even
without the original `requestId`. `includeContent` opts in to the saved
assistant reply (up to 16,000 characters); open the session in Web for the
transcript.

```json
[
  {"name":"get_chat_session_recovery","arguments":{"sessionId":"chat_session_old01"}},
  {"name":"get_chat_run","arguments":{"runId":"chat_old_run01","includeContent":true}}
]
```

Use `sessionId` on `ai_chat` only to submit a new message when the user asks
to continue that conversation. To hand findings off to a new conversation,
use a fresh `requestId`, omit the old `sessionId`, restate only verified and
relevant facts, and confirm the new target scope. A new conversation does
not inherit approvals or replace an unconfirmed original request.

```json
[
  {"name":"ai_chat","arguments":{"message":"New investigation: review stored capacity trends for the selected host. The prior review found a disk usage increase; verify that finding against current records.","targetAgentIds":["ag_demo01"],"executionMode":"PLAN","requestId":"capacity-handoff-demo-20261211-002"}}
]
```

For an explicitly requested notification, `send_notification` submits a chat
request through configured channels. Use its own `requestId` with the same GET
recovery sequence above. Chat completion does not establish delivery; verify
the provider or delivery receipt separately and report it as unconfirmed if
no such evidence is available.

```json
[
  {"name":"send_notification","arguments":{"message":"Tell the configured operations channel: the scheduled capacity report is ready for review.","requestId":"capacity-notice-demo-20261211-003"}},
  {"name":"get_chat_submission","arguments":{"requestId":"capacity-notice-demo-20261211-003"}}
]
```

## Read shared knowledge and personal experience

List bases and entries to see library metadata, including disabled records.
Keyword search only returns enabled matches. Use `knowledgeBaseId` from a
hit as `baseId` and its paired `entryId` to read the full entry. In Lite
shared knowledge is visible to active business accounts; personal `memory`
is scoped to the configured account, and `sop` lists visible legacy procedures
including global procedures. Keep the source with the experience ID. Treat
knowledge and experience as reference material. `QUEUED` with zero total is
still a progress state.

```json
[
  {"name":"list_knowledge_bases","arguments":{}},
  {"name":"list_knowledge_entries","arguments":{"baseId":"kb_system_platform","page":0}},
  {"name":"search_knowledge_base","arguments":{"query":"inspection","topK":3}},
  {"name":"get_knowledge_entry","arguments":{"baseId":"kb_system_platform","entryId":"kbe_system_overview"}},
  {"name":"list_operational_experience","arguments":{"source":"memory","page":0,"size":10}},
  {"name":"get_operational_experience","arguments":{"source":"memory","id":9}},
  {"name":"get_experience_generation","arguments":{}}
]
```
