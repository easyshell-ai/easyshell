<p align="center">
  <img src="docs/images/logo.png" alt="EasyShell logo" width="180" />
</p>

<h1 align="center">EasyShell</h1>

<p align="center">
  <strong>An open-source, self-hosted AI workspace for Linux server operations.</strong>
</p>

> Why is `/var/log` at 92% on `api-03`? Check the evidence and ask before making changes.

<p align="center">
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="MIT License" /></a>
  <a href="https://github.com/easyshell-ai/easyshell/releases/latest"><img src="https://img.shields.io/github/v/release/easyshell-ai/easyshell?label=release&amp;color=2ea44f" alt="Latest EasyShell release" /></a>
  <a href="https://docs.easyshell.ai"><img src="https://img.shields.io/badge/docs-docs.easyshell.ai-green.svg" alt="Documentation" /></a>
  <a href="https://discord.gg/akQqRgNB6t"><img src="https://img.shields.io/badge/Discord-Join%20Us-7289da?logo=discord&logoColor=white" alt="Discord" /></a>
</p>

<p align="center">
  English | <a href="./README.zh-CN.md">简体中文</a> | <a href="./README.zh-TW.md">繁體中文</a> | <a href="./README.ko.md">한국어</a> | <a href="./README.ru.md">Русский</a> | <a href="./README.ja.md">日本語</a>
</p>

<p align="center">
  <a href="#quick-start">Quick start</a> · <a href="#product-tour">Product tour</a> · <a href="#4-hosts-and-clusters">Hosts and clusters</a> · <a href="https://docs.easyshell.ai">Docs</a> · <a href="https://easyshell.ai/blog">Engineering blog</a>
</p>

## Start the investigation in chat

Select `api-03` in AI Chat. In this example, `gateway/access.log` alone accounts for 60 GiB of the 92 GiB in use. The log hasn't rotated in six days. The output of `logrotate -d` points to a duplicate rule in `/etc/logrotate.d/gateway-old`.

The assistant proposes disabling the duplicate rule, rotating the log and compressing the closed file. Review the evidence and the proposed change together. **Plan mode does not authorize a repair.**

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-chat.webp" />
    <img src="docs/images/v208/light/ai-chat.webp" alt="AI Chat investigating disk usage on api-03" width="100%" />
  </picture><br />
  <sub>Disk usage investigation in AI Chat. All screenshots use an English interface and synthetic sample data.</sub>
</p>

## AI Operations in 2.0.8: when the alert comes back

Create an operations plan in chat and choose the host and alert threshold. When the alert fires with AI wake-ups enabled, the assistant checks fresh evidence before proposing a repair. Check the target host, expand the script or select **Ask about the proposal** before deciding.

- **Allow once** approves this run only. EasyShell independently measures disk usage again and records the before and after readings. A successful script exit alone doesn't establish recovery. A verified repair can inform the next investigation, but the approval expires with this run.
- **Always allow** is available for eligible repairs and takes effect only after a successful retest. If the same issue recurs, automatic repair requires a matching host identity, script version and monitoring conditions. You can revoke the authorization at any time.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/ai-ops.webp" />
    <img src="docs/images/v208/light/ai-ops.webp" alt="AI Operations records for api-03 and other hosts" width="100%" />
  </picture><br />
  <sub>Operations records track incident status separately from repair outcome.</sub>
</p>

## How chat reaches a host

**Progressive tool discovery.** The model finds and loads tools as the investigation develops. A follow-up about log rotation can reuse tools already selected in this session. Finding a tool gives the model a way to request an action, not permission to carry it out.

**Server and Agent.** The Server checks the execution mode, target scope, permissions and required approvals before dispatch. The Go Agent on the host collects metrics, runs dispatched jobs and returns output. The Server keeps the execution record so the next person on call can compare the proposed fix with what actually happened.

<a name="benchmark-100-managed-rca-containers"></a>

## Performance benchmark: 100 Linux containers on 2.0.7

We ran one Agent in each of **100 Linux containers** and connected them to one
EasyShell 2.0.7 controller with **2 vCPUs / 2 GiB of RAM**. All 100 were online
in each of 18 idle checks, with host-list latency at **783 ms P50 / 1456 ms P95**.
One read-only disk usage query (`df -h`) succeeded on **100/100 targets**,
with whole-task completion in **25.917 s**. This measures a read-only task, not the time to diagnose, repair or retest an incident.

[Read the full benchmark, methodology, and source data](https://easyshell.ai/benchmarks/easyshell-2-0-7-rca-100)

## Quick Start

### EasyShell preinstalled on RainYun

When ordering a RainYun server, select EasyShell under “Operating system and preinstalled software.” We recommend at least **2 vCPUs and 2 GB of RAM (2C2G)**. The button uses a referral link.

[![Deploy EasyShell on RainYun](https://rainyun-apps.cn-nb1.rains3.com/materials/deploy-on-rainyun-en.svg)](https://www.rainyun.com/MTg5Mjcw_)

### Self-host on Linux

Install on a fresh Linux host with one command:

```bash
curl -fsSL https://easyshell.ai/install.sh | bash
```

The installer prepares Docker when needed, pulls the verified 2.0 release, creates the private secrets volume, starts the stack, and prints the setup URL.

Read the one-time setup token in a private terminal:

```bash
easyshell token
```

Then open the setup page and enter the token, your chosen username and password:

```text
http://localhost:18880/setup
```

There is no default account. If the CLI is not available yet, use `docker exec easyshell-server cat /secrets/setup_token`. Connect a test host, configure an AI model, then select the host and try this prompt in **Plan** mode:

> Show the latest disk usage for the selected host. Flag filesystems above 85%. Do not make any changes.

**Requirements:** Ubuntu 22.04–26.04, Debian 12/13 and derivatives (Linux Mint, Pop!_OS, Kali, Raspbian); RHEL/Rocky/Alma/Oracle 8/9/10, CentOS Stream 9/10, Fedora, Amazon Linux 2/2023; openSUSE Leap 15.6/16, SLES 15/16; Alpine 3.20+; Arch/Manjaro; x86_64 or aarch64; 2 GB RAM recommended; 5 GB free disk. The installer can install Docker Engine 24+ (current 28/29 recommended) and Compose v2.20+ on supported package managers; other distributions need Docker pre-installed. CentOS 7/8 and other end-of-life releases are best-effort because their upstream mirrors may be unavailable. On Alpine, install `bash`, `curl` and `ca-certificates` first (`apk add --no-cache bash curl ca-certificates`). Below 2 GB RAM the installer warns but continues; reduce `JAVA_OPTS` and `EASHELL_CODE_MEMORY` for smaller hosts.

---

## Product Tour

### Knowledge Base

Use the `+` menu to attach a file or select knowledge bases, Skills and MCP connections for one message. MCP calls are restricted to eligible read-only tools and follow the configured approval rules. Track delegated tasks in chat and save findings in project notes.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/knowledge.webp" />
    <img src="docs/images/v208/light/knowledge.webp" alt="EasyShell knowledge base" width="92%" />
  </picture>
</p>

### 1. Host security and evidence

The risk register brings together findings, severity rationale, references and proposed repairs.

- Risk detail keeps the target host, generation, and online state attached to the finding.
- The risk detail distinguishes observed facts from AI assessment.
- Evidence preserves the command output and verification conclusion.
- Disposition history records who acknowledged, reopened, accepted, or resolved the risk.

### 2. Visual workflows

Build a reusable runbook on the canvas with scripts, conditions, AI analysis, notifications, and human approval steps. Published workflows are versioned, and run history lets you review results by step.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/workflows.webp" />
    <img src="docs/images/v208/light/workflows.webp" alt="Disk capacity review in the workflow editor" width="92%" />
  </picture>
</p>

### 3. Multi-host terminal and files

Open up to ten hosts side by side. Use the terminal to work across hosts and track their output. The file workspace gives each host its own browser, with batch selection and cross-host transfer.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/terminal.webp" />
    <img src="docs/images/v208/light/terminal.webp" alt="Browser terminal workspace" width="92%" />
  </picture>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/files.webp" />
    <img src="docs/images/v208/light/files.webp" alt="Host file browser" width="92%" />
  </picture>
</p>

### 4. Hosts and clusters

Browse the host list in table or card view. Search by hostname or IP, filter by cluster or status, and check CPU, memory, disk trends, and the last heartbeat. Onboard servers individually or import them in bulk from CSV.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/hosts.webp" />
    <img src="docs/images/v208/light/hosts.webp" alt="Managed hosts in EasyShell" width="92%" />
  </picture>
</p>

Group hosts by environment or service. The cluster view shows member counts, online status, and a resource summary for each group.

**Rule engine.** Create a rule cluster to group hosts automatically by operating system, CPU, memory, disk capacity, host tags, or Shell output. Combine conditions into nested all/any groups, preview who would join or leave, and review what actually changed after a scheduled or manual refresh. [Read the rule engine guide](https://docs.easyshell.ai/guides/rule-engine/).

### 5. Operations dashboard

The operations dashboard puts fleet health, task throughput, unresolved risk and pending approvals on one screen.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/dashboard.webp" />
    <img src="docs/images/v208/light/dashboard.webp" alt="EasyShell operations dashboard" width="92%" />
  </picture>
</p>

Switch to **Game View** for a separate floorplan of the hosts and clusters that need attention.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/game-view.webp" />
    <img src="docs/images/v208/light/game-view.webp" alt="Game View groups ten hosts by cluster and highlights high CPU usage on worker-03." width="92%" />
  </picture>
</p>

### 6. Script library and task history

Save scripts and templates for recurring work, or adapt a local copy of a runbook from the Script Market. Use the Task Center to check execution status and open the results for each target host.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/v208/tasks.webp" />
    <img src="docs/images/v208/light/tasks.webp" alt="Task Center execution history" width="92%" />
  </picture>
</p>

- Script library with templates, versioning, and target selection.
- Task center with success, failure, timeout, partial failure, and pending-approval states.
- Every dispatch uses the same risk gate, streaming log path, and audit trail.

### 7. Scheduled inspections and audit

Scheduled AI inspections analyze host output and turn it into a report. Audit events record who did what, to which resource, from where, and whether it succeeded.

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
| Server | Java 17, Spring Boot 4.2, Spring AI, Spring Security, Flyway |
| Agent | Go 1.26, single binary, zero runtime dependencies |
| Web | React 19, TypeScript, Vite 8, Ant Design 6 |
| Data | MySQL 8.4, Redis 7 |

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
