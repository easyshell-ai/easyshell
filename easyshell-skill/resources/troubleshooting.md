# EasyShell and MCP Troubleshooting

## Skill is missing or a resource link fails

- Confirm that the client's skills directory contains `easyshell/SKILL.md`
  and the sibling `easyshell/resources/` directory. Copying `SKILL.md` alone
  omits the references.
- Check the project from which the client loads skills. In OpenCode V2, use
  the exact Skill ID `easyshell` and check whether a different skill with that
  ID takes precedence or the active agent lacks permission to load it.

## MCP cannot start or shows different tools

- Confirm that `node` is available to the client and that the absolute path
  to the built `dist/index.js` is correct. Check the package with
  `node /absolute/path/to/easyshell-mcp/dist/index.js --version`.
- Compare `tools/list` against the [tool catalog](tool-catalog.md). The Skill
  documents the accompanying 2.0.0 source build and tarball; npm `latest`
  was 1.1.0 when checked. An earlier build can also report 2.0.0, so the
  version string alone does not establish the tool set.
- Check the client's configuration format. OpenCode V2 uses `mcp.servers`
  with a `command` array and `environment`. Use `opencode mcp list` to check
  discovery and connection. The [deployment guide](deployment-guide.md) has
  the full stdio example.

## Backend unavailable or login fails

- Make these checks from the machine where the **MCP process** runs. On the
  Compose host, `curl -fsS http://127.0.0.1:18080/actuator/health` checks the
  backend process. For a remote backend, use the configured HTTPS origin and
  check `/api/v1/setup/status` through that origin. A working MCP connection
  does not establish EasyShell API reachability or authentication.
- The setup status response includes `data.initialized`. If it is `false`,
  have the deployer complete `/setup` in EasyShell Web. For an already
  initialized backend, verify that the configured account can sign in, and
  that the client process supplies `EASYSHELL_USER` and `EASYSHELL_PASS`.
- A backend authorization denial is an account or scope decision. Check
  permissions for the host or operation in EasyShell and report the denial.
  For HTTP MCP, check the configured EasyShell account rather than the
  client's MCP token. Keep passwords, tokens, and full headers out of logs.
- `get_platform_version` reports the running backend version and its target
  Agent version. `get_ai_readiness` diagnoses configuration; a ready result
  does not exercise the model provider.

## Remote MCP transport fails

- Point the MCP client to `/mcp` for Streamable HTTP. Check that the client
  sends the configured Bearer token; a transport-layer `401` is separate
  from EasyShell API login. `GET /health` on the MCP listener only indicates
  that the listener is up.
- On a Host or Origin rejection, verify the URL and reverse-proxy headers
  against the [MCP server's transport setup](https://github.com/easyshell-ai/easyshell/tree/main/easyshell-mcp#streamable-http-and-legacy-sse).
  For HTTP `421` behind a proxy, ensure the forwarded `Host` matches the
  host and any non-default port in `MCP_ALLOWED_ORIGINS`.
  If the client's transport session expired, reconnect the client and check
  the original task or chat request before sending another operation.

## Host is offline

Check the host's enrollment and connection status in EasyShell Web.
On an authorized host, check Agent logs for DNS, TLS, and authentication
errors and verify that it can reach the enrollment URL. Use `list_hosts` and
`get_host_connectivity` to confirm the ID, current connection flag and
heartbeat before selecting the host for a task.

## Inventory changed or manual membership conflicts

- If the inventory's `snapshotTaskId` changes while paging, restart with
  the first page. If the generation changed, check the host identity and read
  the current snapshot. A missing snapshot or unsupported source does not
  establish an empty inventory.
- On a manual membership conflict, reread the cluster revision and selected
  host generations. Review the actual changes before asking to apply them
  again. If a response was lost, read the current membership rather than
  replaying the change.

## Waiting for approval or user input

- If `execute_script` returns `449` / `APPROVAL_REQUIRED`, do not claim
  execution and do not repeat the request to clear the gate. Have an
  authorized person review the intended script and targets using the
  EasyShell task UI. There is no pending task ID to pass to `approve_task`
  in this response.
- `ai_chat` and `send_notification` can return the general MCP run state
  `WAITING_INPUT`. Read `get_chat_session_recovery` and open its `sessionPath`
  to see the specific approval or question. Let the authorized person decide
  or answer there. Check for a successor run in the same session afterward.
- For a waiting workflow, use `get_workflow_run` and match `runId` in
  `list_workflow_approvals`. Open the run in Web for the workflow approval;
  `approve_task` is for existing execution tasks, not workflow approvals.

## Task or chat outcome is unknown

- For a script with a known task ID, use `get_task_detail` with
  `summaryOnly: true` and inspect all host job states and exit codes. If no
  ID was returned, search recent tasks and the Web task history by name,
  time and targets. A transport timeout is not proof that execution failed.
- For `ai_chat` or `send_notification`, use `get_chat_submission` with the
  original `requestId` and same EasyShell account. Then read `runId` with
  `get_chat_run` and `sessionId` with `get_chat_session_recovery` when
  available. `RUNNING` and `STOPPING` are active; `UNKNOWN`, `statusReadFailed`,
  `404` / `NOT_FOUND` and an unavailable session do not settle the outcome.
  Use these GETs without sending a replacement. Chat completion does not
  confirm notification delivery.
- If an inspection trigger times out, match the original occurrence by
  schedule and time with `list_schedule_occurrences`. Follow any linked
  report, task or security scan ID and record what is known without starting
  a duplicate run.
