<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell logo" width="180" />
</p>

<h1 align="center">EasyShell</h1>

<p align="center">
  <strong>From intent to uptime.</strong><br />
  The AI-native operations agent for servers, scripts, and incidents.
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

<p align="center">
  <img src="docs/images/easyshell-tour.gif" alt="EasyShell product tour: dashboard, game view, AI chat, hosts, terminal, files, scripts, tasks, workflows, inspections, security, clusters and audit" width="100%" />
</p>

<p align="center"><sub>Screenshots show a synthetic demo environment with documentation-range addresses.</sub></p>

## What's new in 2.0

- **AI chat as the operations workspace** — live host context, plans, scripts, and approvals in one conversation.
- **Multi-host terminal and file workspace** — up to ten hosts side by side, with per-host file browsers and transfer.
- **Game View** — the fleet floorplan that turns health, cluster, and attention data into a spatial view.
- **Workflow engine** — versioned runbooks with conditions, AI analysis, human approval gates, and auditable runs.
- **Security and inspections** — AI inspection reports, a host risk register, and a complete audit trail.

## Why EasyShell?

Most infrastructure tools still make you translate intent into shell commands, SSH windows, and dashboards by hand. EasyShell closes that loop:

**Tell EasyShell what should be true. It gathers context, plans the work, runs it across the fleet, verifies the result, and leaves an audit trail.**

AI is the operator. You remain the decision-maker.

- **Ask instead of assemble.** Describe the outcome in chat; EasyShell connects it to live host context, scripts, tasks, and recent changes.
- **Act with a safety envelope.** Risk classification, approval gates, versioned workflows, and a complete audit trail stay in the path of every action.
- **Work across the fleet, not one box at a time.** Multi-host terminals, multi-host file workspaces, clusters, and parallel task execution.
- **Prove what happened.** Every run, approval, security finding, and configuration change is inspectable.

---

## Product Tour

### 1. An operations agent, not a chat box

Ask a real operational question. EasyShell correlates fleet health, recent changes, task history, and security signals, then proposes the next safe action. The conversation keeps the host context and the reasoning trail together.

<p align="center">
  <img src="docs/images/ai-chat.png" alt="EasyShell AI Chat investigating a 5xx spike with host context and a proposed next action" width="92%" />
</p>

- Investigate incidents with live host and fleet context.
- Turn a goal into a plan, then into scripts, tasks, or approval requests.
- Keep sensitive values filtered and high-risk actions behind human approval.

### 2. See the fleet as a system

The operations dashboard puts fleet health, task throughput, unresolved risk, and pending approvals on one screen. **Game View** turns the same live data into a spatial floorplan, so you can see which team, cluster, or host needs attention at a glance.

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="EasyShell operations dashboard with fleet health, task activity, security posture and cluster coverage" width="92%" />
</p>

<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="EasyShell Game View: live fleet floorplan with hosts, clusters and attention states" width="92%" />
</p>

### 3. Hosts with context, not just a list

Every host carries its identity, tags, cluster, heartbeat, and live resource trends. CPU, memory, and disk sparklines make drift and pressure visible before they become incidents.

<p align="center">
  <img src="docs/images/host-management.png" alt="EasyShell host management with CPU, memory and disk trends" width="92%" />
</p>

- Online / unstable / offline state with last heartbeat.
- Cluster membership, tags, and host actions in the same view.
- Resource history for fleet-wide and per-host analysis.

### 4. Many hosts, one terminal — and one file workspace

Open up to ten hosts side by side. Run a change on several machines without losing the output of the one that matters. The file workspace gives every selected host its own browser, with batch selection and cross-host transfer.

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="EasyShell multi-host terminal workspace with two live terminals side by side" width="92%" />
</p>

<p align="center">
  <img src="docs/images/file-workspace.png" alt="EasyShell multi-host file workspace with per-host file managers and multi-file selection" width="92%" />
</p>

### 5. Automation with review, approvals, and receipts

Scripts are reusable assets. Tasks are fleet-wide executions. Workflows turn a runbook into a versioned graph with human gates, conditions, AI analysis, and an auditable run history.

<p align="center">
  <img src="docs/images/workflows.png" alt="EasyShell workflow library with published and draft workflows and run statistics" width="92%" />
</p>

- Script library with templates, versioning, and target selection.
- Task center with success, failure, timeout, partial failure, and pending-approval states.
- Workflow nodes for scripts, conditions, approvals, notifications, AI analysis, and structured output.
- Every dispatch uses the same risk gate, streaming log path, and audit trail.

### 6. Inspections and security that explain themselves

Scheduled AI inspections analyze host output and turn it into a report. The security workspace keeps a risk register with severity, disposition, host generation, evidence, and a recommended remediation path.

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="EasyShell AI inspection reports with status, targets and post-processing results" width="92%" />
</p>

<p align="center">
  <img src="docs/images/security.png" alt="EasyShell host security risk register with severity, disposition and last-seen evidence" width="92%" />
</p>

### 7. Every action has a trail

Audit events record who did what, to which resource, from where, and whether it succeeded. Cluster and host identity views keep the fleet organized without losing the history behind a change.

<p align="center">
  <img src="docs/images/audit-log.png" alt="EasyShell audit log with user, action, resource, IP address, result and time" width="92%" />
</p>

<p align="center">
  <img src="docs/images/clusters.png" alt="EasyShell cluster management with member counts and live resource averages" width="92%" />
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

## Quick Start

**Requirements:** Linux with Docker 24+ and Compose 2.20+. The installer supports Ubuntu 22.04/24.04, Debian 12, and Rocky/Alma 9.

```bash
git clone https://github.com/easyshell-ai/easyshell.git
cd easyshell
./install.sh --version 2.0.0
```

The installer pulls the release images, creates the private secrets volume, waits for the stack to become healthy, and prints the setup URL. On first boot, open:

```text
http://localhost:18880/setup
```

Enter the deployment setup token, create the first account, and sign in. The token is generated inside the private `easyshell_secrets` volume; it is never printed in logs or stored in ordinary configuration.

Useful commands:

```bash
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
