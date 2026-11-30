<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell logo" width="180" />
</p>

<h1 align="center">EasyShell</h1>

<p align="center">
  <strong>The operations layer for AI.</strong><br />
  Hosts, context, inspections, and security in one workspace — built for AI to operate, designed for humans to trust.
</p>

<p align="center">
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="MIT License" /></a>
  <a href="https://github.com/easyshell-ai/easyshell/releases/tag/v2.0.0"><img src="https://img.shields.io/badge/release-v2.0.0-2ea44f.svg" alt="Release v2.0.0" /></a>
  <a href="https://docs.easyshell.ai"><img src="https://img.shields.io/badge/docs-docs.easyshell.ai-green.svg" alt="Documentation" /></a>
  <a href="https://discord.gg/akQqRgNB6t"><img src="https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white" alt="Discord" /></a>
</p>

<p align="center">
  English | <a href="./README.zh-CN.md">简体中文</a> | <a href="./README.zh-TW.md">繁體中文</a> | <a href="./README.ko.md">한국어</a> | <a href="./README.ru.md">Русский</a> | <a href="./README.ja.md">日本語</a>
</p>

---

## Quick Start

Install on a fresh Linux host with one command:

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

The installer prepares Docker when needed, pulls the verified 2.0 release, creates the private secrets volume, starts the stack, and prints the setup URL.

Open the setup page and create the first account:

```text
http://localhost:18880/setup
```

The setup token lives in the private secrets volume and is never printed in logs. There is no default account.

**Requirements:** Ubuntu 22.04/24.04, Debian 12, or Rocky/Alma 9; x86_64 or aarch64; 2 GB RAM; 5 GB free disk. Docker is installed automatically when missing on supported systems.

---

<p align="center">
  <img src="docs/images/easyshell-tour.gif" alt="EasyShell product tour: dashboard, game view, AI chat, host security, hosts, terminal, files, workflows, inspections and audit" width="100%" />
</p>

<p align="center"><sub>Screenshots show a synthetic demo environment with documentation-range addresses.</sub></p>

## What's new in 2.0

- **Host security as a first-class workspace** — a risk register with evidence, disposition history, remediation plans, and references.
- **AI chat as the operations workspace** — live host context, plans, scripts, and approvals in one conversation.
- **Multi-host terminal and file workspace** — up to ten hosts side by side, with per-host file browsers and transfer.
- **Game View** — the fleet floorplan that turns health, cluster, and attention data into a spatial view.
- **Workflow engine** — versioned runbooks with conditions, AI analysis, human approval gates, and auditable runs.

## Why EasyShell?

Most operations tools are built for a human clicking a dashboard. EasyShell is built for AI to operate.

It gives the agent a durable workspace — hosts, scripts, clusters, inspections, findings, approvals, and the memory of what happened — plus the tools to act on it. Humans keep the decisions, the risk gates, and the audit trail.

> Think of EasyShell as the agent's operations notebook and toolbelt: it remembers the fleet, writes and runs the runbook, investigates what changed, and records the proof.

**AI is the operator. You remain the decision-maker.**

- **For AI: a real operations surface.** Host inventory, command execution, live context, file access, security findings, and workflow steps are exposed as first-class tools.
- **For humans: a reason to trust it.** Risk classification, approval gates, host identity generations, and a complete audit trail surround every action.
- **For the team: one shared memory.** The agent and the on-call engineer see the same hosts, the same history, and the same evidence.

---

## Product Tour

### 1. Host security that explains itself

Host security is not a scanner bolted onto a dashboard. It is a working risk register: every finding carries its host generation, evidence, severity rationale, disposition history, references, and a remediation path. AI can investigate, verify, and prepare a fix; humans decide what gets executed.

<p align="center">
  <img src="docs/images/security.png" alt="EasyShell host security risk register with severity, disposition and last-seen evidence" width="92%" />
</p>

<p align="center">
  <img src="docs/images/security-finding.png" alt="EasyShell risk detail with target host, AI severity rationale, observed issue and remediation plan" width="92%" />
</p>

<p align="center">
  <img src="docs/images/security-finding-evidence.png" alt="EasyShell risk evidence with command output, observations and disposition history" width="92%" />
</p>

- Risk detail keeps the target host, generation, and online state attached to the finding.
- AI assessment separates observed fact from attack scenario and severity rationale.
- Evidence preserves the command output and verification conclusion.
- Disposition history records who acknowledged, reopened, accepted, or resolved the risk.

### 2. An operations agent, not a chat box

Ask a real operational question. EasyShell correlates fleet health, recent changes, task history, and security signals, then proposes the next safe action. The conversation keeps the host context and the reasoning trail together.

<p align="center">
  <img src="docs/images/ai-chat.png" alt="EasyShell AI Chat investigating a 5xx spike with host context and a proposed next action" width="92%" />
</p>

- Investigate incidents with live host and fleet context.
- Turn a goal into a plan, then into scripts, tasks, or approval requests.
- Keep sensitive values filtered and high-risk actions behind human approval.

### 3. See the fleet as a system

The operations dashboard puts fleet health, task throughput, unresolved risk, and pending approvals on one screen. **Game View** turns the same live data into a spatial floorplan, so you can see which team, cluster, or host needs attention at a glance.

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="EasyShell operations dashboard with fleet health, task activity, security posture and cluster coverage" width="92%" />
</p>

<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="EasyShell Game View: live fleet floorplan with hosts, clusters and attention states" width="92%" />
</p>

### 4. Hosts with context, not just a list

Every host carries its identity, tags, cluster, heartbeat, and live resource trends. CPU, memory, and disk sparklines make drift and pressure visible before they become incidents.

<p align="center">
  <img src="docs/images/host-management.png" alt="EasyShell host management with CPU, memory and disk trends" width="92%" />
</p>

### 5. Many hosts, one terminal — and one file workspace

Open up to ten hosts side by side. Run a change on several machines without losing the output of the one that matters. The file workspace gives every selected host its own browser, with batch selection and cross-host transfer.

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="EasyShell multi-host terminal workspace with two live terminals side by side" width="92%" />
</p>

<p align="center">
  <img src="docs/images/file-workspace.png" alt="EasyShell multi-host file workspace with per-host file managers and multi-file selection" width="92%" />
</p>

### 6. Automation with review, approvals, and receipts

Scripts are reusable assets. Tasks are fleet-wide executions. Workflows turn a runbook into a versioned graph with human gates, conditions, AI analysis, and an auditable run history.

<p align="center">
  <img src="docs/images/workflows.png" alt="EasyShell workflow library with published and draft workflows and run statistics" width="92%" />
</p>

- Script library with templates, versioning, and target selection.
- Task center with success, failure, timeout, partial failure, and pending-approval states.
- Workflow nodes for scripts, conditions, approvals, notifications, AI analysis, and structured output.
- Every dispatch uses the same risk gate, streaming log path, and audit trail.

### 7. Inspections and audit that leave a trail

Scheduled AI inspections analyze host output and turn it into a report. Audit events record who did what, to which resource, from where, and whether it succeeded.

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="EasyShell AI inspection reports with status, targets and post-processing results" width="92%" />
</p>

<p align="center">
  <img src="docs/images/audit-log.png" alt="EasyShell audit log with user, action, resource, IP address, result and time" width="92%" />
</p>

---

## Built for Safe Autonomy

EasyShell is designed for teams that want AI speed without giving up operational control.

| Control | What it gives you |
|---|---|
| **Risk classification** | Commands are classified before dispatch; high-risk actions can require explicit confirmation. |
| **Approval gates** | Tasks and workflow nodes can pause for a human decision, with the approver and reason recorded. |
| **Host identity generations** | Dispatches are fenced to the host generation that was observed and approved. |
| **Sensitive-data filtering** | Credentials and connection strings are masked in AI context and logs. |
| **Complete audit trail** | Logins, executions, approvals, security dispositions, and configuration changes are traceable. |
| **Versioned workflows** | Published definitions are immutable; each run records the version, inputs, and risk snapshot. |

See [SECURITY.md](./SECURITY.md) for the trust model and known limits.

---

## Connect Your AI Client

EasyShell ships two companion components for AI clients:

- **`easyshell-mcp`** — a [Model Context Protocol](https://modelcontextprotocol.io) server that exposes hosts, scripts, tasks, and inspections as MCP tools. Published as [`@easyshell/mcp-server`](https://www.npmjs.com/package/@easyshell/mcp-server).
- **`easyshell-skill`** — a `SKILL.md` definition that teaches an assistant when and how to use EasyShell, including the workflows and safety rules.

```json
{
  "mcpServers": {
    "easyshell": {
      "command": "npx",
      "args": ["-y", "@easyshell/mcp-server"],
      "env": {
        "EASYSHELL_URL": "http://localhost:18080",
        "EASYSHELL_USER": "your-user",
        "EASYSHELL_PASS": "your-password"
      }
    }
  }
}
```

The MCP server calls the same REST API as the web console. Risk classification, approval workflows, and audit logging still apply. See [`easyshell-mcp/README.md`](./easyshell-mcp/README.md) for the full tool surface and HTTP transport options.

---

## Deployment

The one-line installer is the recommended path. It downloads the release bundle, verifies its checksum, and installs into `~/easyshell`:

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

Useful commands after installation:

```bash
cd ~/easyshell
./install.sh --dry-run                          # read-only preflight and plan
./install.sh update --maintenance-confirmed    # backed-up update
./install.sh status                            # containers and health
./install.sh uninstall                         # stop everything; keep data volumes
./install.sh --build                           # build from this source tree
```

For production, terminate TLS in an operator-managed reverse proxy, expose only the TLS port, and keep MySQL, Redis, and the backend port on loopback. Set `PROVISION_SERVER_URL` or `server.external-url` so agents can reach the web endpoint.

---

## Architecture

```text
┌──────────────┐        HTTP / WebSocket        ┌──────────────────┐
│ EasyShell    │◄──────────────────────────────►│ EasyShell        │
│ Agent (Go)   │  register / heartbeat / exec   │ Server (Java)    │
└──────────────┘                                └────────┬─────────┘
                                                         │
                                                ┌────────┴─────────┐
                                                │ EasyShell Web    │
                                                │ React + Ant Design│
                                                └──────────────────┘
```

| Component | Technology |
|---|---|
| Server | Java 17, Spring Boot 4.1, Spring AI, Spring Security, Flyway |
| Agent | Go 1.26, single binary, zero runtime dependencies |
| Web | React 19, TypeScript, Vite 8, Ant Design 6 |
| Data | MySQL 8.0, Redis 7 |

## Project Structure

```text
easyshell/
├── easyshell-server/      # Central management server (Java / Spring Boot)
├── easyshell-agent/       # Agent client (Go, single binary)
├── easyshell-web/         # Web console (React + Ant Design)
├── easyshell-mcp/         # MCP server for AI clients
├── easyshell-skill/       # SKILL.md definition for AI assistants
├── docker-compose.yml     # Production deployment
├── docker-compose.build.yml
├── install.sh             # Install, update, status, uninstall
└── .env.example
```

## Documentation

- [docs.easyshell.ai](https://docs.easyshell.ai) — installation, configuration, and guides
- [SECURITY.md](./SECURITY.md) — trust model and known limits
- [CHANGELOG.md](./CHANGELOG.md) — release history

## Community

[![Discord](https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white)](https://discord.gg/akQqRgNB6t)

Join the Discord community for support, discussions, and release updates: **[https://discord.gg/akQqRgNB6t](https://discord.gg/akQqRgNB6t)**

## License

[MIT](./LICENSE) © EasyShell
