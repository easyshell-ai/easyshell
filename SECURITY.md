# Security Policy

## Supported Versions

Security fixes are released for the current minor series and the one immediately before it. Upgrade before reporting a bug that may already be fixed.

| Version | Supported | Notes |
|---|---|---|
| 2.0.x | :white_check_mark: | Current series — security fixes and patch releases |
| 1.2.x | :warning: | Critical fixes only during the 2.0 migration window |
| < 1.2 | :x: | No longer supported |

The running version is shown in the bottom-left corner of the web UI and served by `GET /api/v1/system/version`.

## Reporting a Vulnerability

**Do not open a public GitHub issue for a security vulnerability.**

Report privately through GitHub Security Advisories:

**https://github.com/easyshell-ai/easyshell/security/advisories/new**

Include:

- a description and impact assessment;
- reproduction steps or a proof of concept;
- affected version(s) and component (`easyshell-server`, `easyshell-web`, `easyshell-agent`);
- any suggested fix or mitigation.

### Response timeline

| Stage | Target |
|---|---|
| Acknowledgment | 48 hours |
| Initial assessment | 7 days |
| Critical fix | 14 days |
| Non-critical fix | Next scheduled release |

We follow a **90-day coordinated disclosure window**. Reporters are credited in the advisory and release notes unless they prefer to remain anonymous.

## Security Model

EasyShell is an AI-native operations agent. The security model assumes that **AI can be wrong, prompt injection exists, and automation will eventually make a mistake**. The product is built so those failures do not become silent privilege escalation.

### Trust boundaries

| Boundary | What crosses it | Default posture |
|---|---|---|
| Browser → Server | Authenticated API and one-time WebSocket tickets | Same-origin, short-lived credentials |
| Server → Agent | Registration, heartbeat, dispatch, terminal and file channels | Agent identity + host generation |
| Server → AI provider | Prompts, bounded host context, tool results | Sensitive-data filtering; provider is operator-chosen |
| Operator network → Web | Setup, login, console, API | Loopback by default; TLS is operator-managed |
| AI output → Execution | Proposed scripts, plans, commands | Never trusted directly; risk gate + approval + audit |

**AI is not a security boundary.** The risk engine, dispatch approval, host identity and audit trail are.

## 2.0 Security Gates

### 1. No default account

A fresh deployment has **no default username or password**. The first account is created through `/setup` using a deployment setup token generated into the private `easyshell_secrets` volume. The token is not printed in logs and is not stored in ordinary system configuration.

### 2. Session and refresh fencing

Access tokens are short-lived. Refresh tokens are rotated and bound to a per-user generation; replaying an old refresh token after a session generation change fails closed. Sessions are invalidated when the account is disabled.

### 3. Active-account authorization

Every API path is authenticated unless explicitly public. WebSocket channels require a one-time ticket, and the server authorizes the resource after the handshake:

- task-log channels verify task ownership;
- terminal channels verify the active host generation;
- file and terminal actions re-check the account and host at the action boundary.

### 4. Risk classification and dispatch approval

Every script is classified before dispatch:

| Level | Behaviour |
|---|---|
| `LOW` | Auto-execute allowed |
| `MEDIUM` | Requires user confirmation |
| `HIGH` | Requires explicit approval |
| `BANNED` | Blocked |

When dispatch approval is enabled, the approval is bound to the actual dispatch intent: script bytes, ordered target `(agentId, generation)` pairs, attempt, acting user and timeout. The binding is signed with a deployment-held HMAC key, consumed once, and checked again at the dispatch chokepoint. A changed script, target set or generation fails closed.

### 5. Host identity generations

Hosts are identified by a permanent `(agentId, generation)` ledger, not by IP address. A dispatch is fenced to the generation that was observed and approved. Rebuilding or re-enrolling a host increments the generation; stale dispatches cannot silently attach to the new host.

### 6. Workflow approval gates

Workflow `approval` nodes suspend the run until an authorized account decides. High-risk script nodes use the same dispatch approval path as ordinary tasks. Approval, rejection, trigger, cancel and publish events are audited synchronously; a failed audit write fails the business action.

### 7. AI tool safety

AI tools call the same REST API and service paths as the web console. They cannot bypass risk classification, approvals, host generations or audit. AI output is data, not authority:

- generated scripts are reviewed and classified before execution;
- AI cannot mark its own work approved;
- prompt injection cannot grant a tool permission it did not already have;
- sensitive values are filtered from AI context and logs.

### 8. Sensitive-data filtering

Credentials, connection strings and exported secrets are masked before AI context or log persistence. The 2.0 filters use bounded, linear-time scans rather than backtracking regular expressions, so crafted input cannot turn masking into a denial-of-service primitive.

### 9. Audit trail

Logins, script and task dispatches, approvals, workflow events, security dispositions and configuration changes are recorded with actor, resource, result, source address and time. High-risk actions are audited on the synchronous path; audit failure blocks the action.

### 10. Input, path and network handling

- Upload temporary names are server-generated and validated.
- File paths are resolved and checked against traversal and symlink escapes.
- URL fields reject unsafe schemes and are normalized before use.
- HTTP/TCP probes are executed by the server and can reach internal targets; restrict container egress when the server must not reach private networks or cloud metadata endpoints.
- Request sizes, pagination and body limits are bounded.

### 11. Release and supply-chain gates

- Release bundles are downloaded from fixed tag URLs and verified with SHA-256.
- Deployment images are pinned by version and digest.
- Updates create a private, checksummed backup before changing the stack.
- The release pipeline runs server, web, agent and security gates; code scanning must be clean before release.
- Lite Sandbox deep JS/Python/thread policy probes run in the release pipeline against the built image. Runtime starts always verify non-root PID 1, dropped capabilities, `NoNewPrivs`, Java 21 and the locked resource version; set `EASHELL_SANDBOX_DEEP_CHECKS=1` to re-enable the expensive probes for diagnostics.
- The container runs with a read-only root filesystem and private writable volumes where supported.

## Deployment Hardening Checklist

- [ ] Put EasyShell behind a TLS reverse proxy; expose only the TLS port.
- [ ] Keep MySQL, Redis and the backend port on loopback or a private network.
- [ ] Run setup immediately and remove access to the setup token.
- [ ] Treat every EasyShell account as a trusted operator; this edition has global host access.
- [ ] Restrict who can reach the console and API.
- [ ] Keep Docker, the host OS and EasyShell updated.
- [ ] Review audit and security findings regularly.
- [ ] Back up the database and the `easyshell_secrets` volume.
- [ ] Set `server.external-url`/`PROVISION_SERVER_URL` to the intended public endpoint.
- [ ] Restrict container egress if probes or AI tools must not reach private networks.

## Known Limits

- **Lite accounts are trusted operators.** Every valid account can reach every active host, including terminals and script execution. There is no per-user host ACL in this edition.
- **TLS is operator-managed.** The default Compose serves HTTP; there is no built-in TLS listener or end-to-end encryption between browser, containers and Agents.
- **Job output is stored verbatim.** If a script prints a secret (`env`, `printenv`, a credentials file), the output is persisted and streamed to the task owner and administrators. Do not print secrets; treat script output as sensitive.
- **AI providers receive the context you send.** Choose the provider and model deliberately; do not send secrets in prompts.
- **Probes can reach internal targets.** The server executes HTTP/TCP probes; restrict egress when this is not acceptable.
- **Agents run with the host OS permissions of their service account.** Run the Agent as a dedicated unprivileged account where the workload allows it.

## Scope

In scope:

- authentication or authorization bypass;
- remote code execution outside intended, approved script execution;
- SQL injection, XSS, CSRF, SSRF;
- credential or secret exposure;
- AI prompt injection that crosses a privilege boundary;
- host identity or dispatch approval bypass;
- agent impersonation or unauthorized enrollment;
- arbitrary file read/write or path traversal.

Out of scope:

- vulnerabilities in third-party dependencies (report upstream);
- denial of service through expected resource consumption;
- issues requiring physical access to the server;
- social engineering.

## Acknowledgments

We appreciate responsible disclosure. Valid reports are credited in the advisory and release notes unless the reporter asks to remain anonymous.
