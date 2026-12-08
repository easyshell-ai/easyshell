<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell logo" width="180" />
</p>

<h1 align="center">EasyShell</h1>

<p align="center">
  <strong>The open-source, self-hosted AI workspace for server operations.</strong><br />
  Start with a question. Decide with evidence.
</p>

<p align="center">
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="MIT License" /></a>
  <a href="https://github.com/easyshell-ai/easyshell/releases/tag/v2.0.3"><img src="https://img.shields.io/badge/release-v2.0.3-2ea44f.svg" alt="Release v2.0.3" /></a>
  <a href="https://docs.easyshell.ai"><img src="https://img.shields.io/badge/docs-docs.easyshell.ai-green.svg" alt="Documentation" /></a>
  <a href="https://discord.gg/akQqRgNB6t"><img src="https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white" alt="Discord" /></a>
</p>

<p align="center">
  English | <a href="./README.zh-CN.md">简体中文</a> | <a href="./README.zh-TW.md">繁體中文</a> | <a href="./README.ko.md">한국어</a> | <a href="./README.ru.md">Русский</a> | <a href="./README.ja.md">日本語</a>
</p>

<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="#product-tour">Product tour</a> · <a href="#4-hosts-and-clusters">Hosts and clusters</a> · <a href="https://docs.easyshell.ai">Docs</a>
</p>

## See it in action

EasyShell is for operators and DevOps teams managing multiple Linux servers. Start in AI chat and use host status, inspection reports, and reusable scripts to inform the next step. Task results and approval records stay in the workspace for follow-up and handoff.

<p align="center">
  <img src="docs/images/ai-chat.png" alt="EasyShell AI chat using tools, a delegated subagent, session tasks, a human approval gate, and project notes to investigate disk growth on db-prod-01" width="100%" />
</p>

<p align="center"><sub>AI Chat in a synthetic demo environment: tool calls, a delegated subagent, session tasks, a human approval gate, and project notes for a disk-growth investigation.</sub></p>

## Why EasyShell?

Think of EasyShell as a shared operations notebook with tools to act. The AI assistant can work with host context and existing scripts, and your team can return to inspection reports, risk findings, and task history when a problem comes back.

- **Investigate with context.** Use host metrics, inspection reports, and security findings to understand what needs attention.
- **Reuse what worked.** Save scripts and versioned runbooks for recurring work. Review proposed changes and configure approval steps where needed.
- **Hand off with evidence.** Refer back to task output, risk disposition history, and approval records instead of reconstructing the incident from chat.

## Quick Start

Install on a fresh Linux host with one command:

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

The installer prepares Docker when needed, pulls the verified 2.0 release, creates the private secrets volume, starts the stack, and prints the setup URL.

Open the setup page and create the first account. Read the one-time setup token with:

```bash
easyshell token
```

Then open the setup page and enter your own username/password:

```text
http://localhost:18880/setup
```

There is no default account. If the CLI is not available yet, use `docker exec easyshell-server cat /secrets/setup_token`. Connect a test host, configure an AI model, then select the host and try this prompt in **Plan** mode:

> Show the latest disk usage for the selected host. Flag filesystems above 85%. Do not make any changes.

**Requirements:** Ubuntu 22.04–26.04, Debian 12/13 and derivatives (Linux Mint, Pop!_OS, Kali, Raspbian); RHEL/Rocky/Alma/Oracle 8/9/10, CentOS Stream 9/10, Fedora, Amazon Linux 2/2023; openSUSE Leap 15.6/16, SLES 15/16; Alpine 3.20+; Arch/Manjaro; x86_64 or aarch64; 2 GB RAM recommended; 5 GB free disk. The installer can install Docker Engine 24+ (current 28/29 recommended) and Compose v2.20+ on supported package managers; other distributions need Docker pre-installed. CentOS 7/8 and other end-of-life releases are best-effort because their upstream mirrors may be unavailable. On Alpine, install `bash`, `curl` and `ca-certificates` first (`apk add --no-cache bash curl ca-certificates`). Below 2 GB RAM the installer warns but continues; reduce `JAVA_OPTS` and `EASHELL_CODE_MEMORY` for smaller hosts.

---

<p align="center">
  <img src="docs/images/easyshell-tour.gif" alt="EasyShell product tour: dashboard, Game View, AI chat, knowledge base, host security, hosts, terminal, files, workflows, inspections and audit" width="100%" />
</p>

<p align="center"><sub>Screenshots show a synthetic demo environment with documentation-range addresses.</sub></p>

## What's new in 2.0

- **Host security as a first-class workspace** — a risk register with evidence, disposition history, remediation plans, and references.
- **Workflow engine** — versioned runbooks with conditions, AI analysis, human approval gates, and auditable runs.
- **Multi-host terminal and file workspace** — up to ten hosts side by side, with per-host file browsers and transfer.
- **AI chat as the operations workspace** — live host context, plans, scripts, and approvals in one conversation.
- **Game View** — the fleet floorplan that turns health, cluster, and attention data into a spatial view.

## Product Tour

### Knowledge Base

<p align="center">
  <img src="docs/images/knowledge-library-en.png" alt="EasyShell Knowledge Base showing shared libraries and sample incident runbooks" width="92%" />
</p>

### 1. Host security and evidence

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
- The risk detail distinguishes observed facts from AI assessment.
- Evidence preserves the command output and verification conclusion.
- Disposition history records who acknowledged, reopened, accepted, or resolved the risk.

### 2. Visual workflows

Build a reusable runbook on the canvas with scripts, conditions, AI analysis, notifications, and human approval steps. Published workflows are versioned, and run history lets you review results by step.

<p align="center">
  <img src="docs/images/workflows.png" alt="EasyShell workflow editor showing a versioned zero-downtime release DAG with an approval gate and health-check branch" width="92%" />
</p>

### 3. Multi-host terminal and files

Open up to ten hosts side by side. Use the terminal to work across hosts and track their output. The file workspace gives each host its own browser, with batch selection and cross-host transfer.

<p align="center">
  <img src="docs/images/terminal-workspace.png" alt="EasyShell multi-host terminal workspace with two live terminals side by side" width="92%" />
</p>

<p align="center">
  <img src="docs/images/file-workspace.png" alt="EasyShell multi-host file workspace with per-host file managers and multi-file selection" width="92%" />
</p>

### 4. Hosts and clusters

Browse the host list in table or card view. Search by hostname or IP, filter by cluster or status, and check CPU, memory, disk trends, and the last heartbeat. Onboard servers individually or import them in bulk from CSV.

<p align="center">
  <img src="docs/images/host-management.png" alt="EasyShell host list with search, cluster filters, host status, and CPU, memory, and disk trends" width="92%" />
</p>

Group hosts by environment or service. The cluster view shows member counts, online status, and a resource summary for each group.

<p align="center">
  <img src="docs/images/clusters.png" alt="EasyShell cluster overview with production, edge, and staging groups and their resource summaries" width="92%" />
</p>

### 5. Dashboard and Game View

The operations dashboard puts fleet health, task throughput, unresolved risk, and pending approvals on one screen. **Game View** turns the same live data into a spatial floorplan, so you can see which team, cluster, or host needs attention at a glance.

<p align="center">
  <img src="docs/images/dashboard-overview.png" alt="EasyShell operations dashboard with fleet health, task activity, security posture and cluster coverage" width="92%" />
</p>

<p align="center">
  <img src="docs/images/dashboard-game-view.png" alt="EasyShell Game View: live fleet floorplan with hosts, clusters and attention states" width="92%" />
</p>

### 6. Script library and task history

Save scripts and templates for recurring work. Use the Task Center to check execution status and open the results for each target host.

<p align="center">
  <img src="docs/images/script-library.png" alt="EasyShell script library with reusable scripts, templates, and version information" width="92%" />
</p>

<p align="center">
  <img src="docs/images/task-center.png" alt="EasyShell Task Center with running, failed, successful, and pending-approval tasks" width="92%" />
</p>

- Script library with templates, versioning, and target selection.
- Task center with success, failure, timeout, partial failure, and pending-approval states.
- Every dispatch uses the same risk gate, streaming log path, and audit trail.

### 7. Scheduled inspections and audit

Scheduled AI inspections analyze host output and turn it into a report. Audit events record who did what, to which resource, from where, and whether it succeeded.

<p align="center">
  <img src="docs/images/ai-inspection.png" alt="EasyShell inspection reports with host scope, report status, and notification results" width="92%" />
</p>

<p align="center">
  <img src="docs/images/audit-log.png" alt="EasyShell audit log with user, action, resource, IP address, result and time" width="92%" />
</p>

---

## Execution Controls

EasyShell supports risk-based dispatch controls. Low-risk tasks can run automatically, and eligible AI operations can be configured to auto-confirm. Human approval steps can be added to workflows.

| Control | What it gives you |
|---|---|
| **Risk classification** | Commands are classified before dispatch; high-risk actions can require explicit confirmation. |
| **Approval gates** | Tasks and workflow nodes can pause for a human decision, with the approver and reason recorded. |
| **Host identity generations** | Dispatches are fenced to the host generation that was observed and approved. |
| **Sensitive-data filtering** | AI context is filtered. Treat raw job output as sensitive. |
| **Audit trail** | Logins, executions, approvals, security dispositions, and configuration changes are traceable. |
| **Versioned workflows** | Published definitions are immutable; each run records the version, inputs, and risk snapshot. |

See [SECURITY.md](./SECURITY.md) for the trust model and known limits.

---

## Deployment

The one-line installer is the recommended path. It downloads the release bundle, verifies its checksum, and installs into `~/easyshell`:

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

The installer registers an `easyshell` command (`/usr/local/bin/easyshell`, or
`~/.local/bin/easyshell` for a non-root install):

```bash
easyshell --help
easyshell status
easyshell start
easyshell stop
easyshell restart
easyshell logs
easyshell update --maintenance-confirmed    # backed-up update
easyshell uninstall                         # remove containers, data, images and installation
easyshell uninstall --keep-data             # remove containers only; keep data and installation
```

The installer is resumable: if a first install is interrupted, rerun the same
command and it reuses the partial bundle/volumes and continues instead of
refusing. From a source tree, the equivalent entry point is:

```bash
cd ~/easyshell
./install.sh --dry-run
./install.sh --build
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

## Star History

<a href="https://www.star-history.com/?type=date&amp;repos=easyshell-ai%2Feasyshell">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date&amp;theme=dark" />
    <img src="https://api.star-history.com/svg?repos=easyshell-ai%2Feasyshell&amp;type=date" alt="EasyShell GitHub star history chart" />
  </picture>
</a>

## License

[MIT](./LICENSE) © EasyShell
