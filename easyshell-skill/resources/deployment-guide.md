# EasyShell Deployment and MCP Setup

## 1. Deploy and initialize EasyShell 2.0.7

On a host you administer with Docker Engine and Docker Compose v2, use the
release Compose file. A fresh installation generates secrets and a one-time
setup token in private volumes; copying `.env.example` is optional.

```bash
git clone --branch v2.0.7 --depth 1 https://github.com/easyshell-ai/easyshell.git easyshell-deploy
cd easyshell-deploy
docker compose up -d
docker compose ps
```

If you already have EasyShell, keep its data and secrets volumes and sign in
with your existing account. To initialize a fresh instance:

1. From the deployment machine, open `http://localhost:18880/setup`. For a
   remote deployment use your trusted HTTPS Web UI's `/setup` page.
2. The deployer reads the setup token in a private terminal with
   `easyshell token` if installed, or `docker compose exec -T easyshell-server cat /secrets/setup_token`
   from the Compose directory. Enter it on the setup page. Keep the token out
   of chat, shared logs, and MCP configuration.
3. Choose the first account's username and password and sign in. There is no
   built-in login. If prompted for a public URL for managed Agents, use the Web
   entry the Agents can reach, preferably HTTPS.

The direct backend API at `http://127.0.0.1:18080` is bound to the Compose
host's loopback by default. Use that API origin when the MCP process runs on
the same host. For MCP on a different host, use an EasyShell HTTPS origin such
as `https://ops.example.com` that routes `/api/` through the Web reverse proxy.
Use the origin alone for `EASYSHELL_URL`. `/setup` is a browser page and
`/mcp` is a separate MCP transport endpoint. Keep port `18080` on loopback when
using a reverse proxy.

To manage a host, add only a host you are authorized to administer using the
EasyShell Web host enrollment flow. Verify it appears online before running
anything. Configure an EasyShell AI model in the Web UI if you intend to use
chat or AI inspection analysis; the basic host list does not require a model.

## 2. Build the MCP package used by this Skill

With Node.js `^22.18.0`, `^24.11.0`, or `>=26.0.0` for development, use the
[`easyshell-mcp` source](https://github.com/easyshell-ai/easyshell/tree/main/easyshell-mcp)
that accompanies this Skill:

```bash
cd /path/to/easyshell-checkout/easyshell-mcp
npm ci
npm run build
node dist/index.js --version
```

The source version is `2.0.0`. The public npm `latest` was `1.1.0` when
checked, so an unversioned `npx @easyshell/mcp-server` does not select this
build. Use the absolute path to `dist/index.js` below, or install a matching
tarball in a persistent directory with
`npm install /absolute/path/easyshell-mcp-server-2.0.0.tgz` and point the
client to that directory's `node_modules/@easyshell/mcp-server/dist/index.js`.
The packaged runtime requires Node.js `>=20`. Compare `tools/list` with the
[tool catalog](tool-catalog.md) even if MCP reports `2.0.0`.

## 3. Connect an MCP client

Set `EASYSHELL_URL`, `EASYSHELL_USER`, and `EASYSHELL_PASS` for the MCP process.
Use the EasyShell account created or assigned to you, not the setup token.
Supply the password from your local environment or a secret store available to
the process running the client.

### OpenCode V2: local stdio

Add the `easyshell` entry to `mcp.servers` in your project's `opencode.json` or
`opencode.jsonc`, preserving existing entries:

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
          "EASYSHELL_URL": "{env:EASYSHELL_URL}",
          "EASYSHELL_USER": "{env:EASYSHELL_USER}",
          "EASYSHELL_PASS": "{env:EASYSHELL_PASS}"
        }
      }
    }
  }
}
```

Use `opencode mcp list` from that project to check discovery and connection,
then ask for the read-only `list_hosts` with `{"status":"online"}` to verify
backend authentication and visibility. A connected MCP session by itself only
verifies the transport and discovery. `get_platform_version` checks the
connected Server and its target Agent version; `get_ai_readiness` checks AI
configuration without calling a model.

This example uses the [OpenCode V2 config format](https://opencode.ai/docs/mcp-servers/).
[OpenCode V1](https://opencode.ai/v1/docs/mcp-servers/) placed `easyshell`
directly under `mcp` and also used an array `command` and `environment`. The V2
`protocol` setting belongs only in the V2 example.

### Other clients

Register `node` with `/absolute/path/to/easyshell-mcp/dist/index.js` as its
argument and supply the same three environment variables in the client's
stdio configuration. Use the client-specific guides for
[Claude Code](https://code.claude.com/docs/en/mcp#option-3-add-a-local-stdio-server),
[Cursor](https://cursor.com/docs/context/mcp), or
[GitHub Copilot in VS Code](https://code.visualstudio.com/docs/agent-customization/mcp-servers).
The `mcpServers` / `command` / `args` / `env` layout used by some clients is
separate from the OpenCode V2 configuration above.

### About `--install`

The MCP binary's `--install` writes client configuration only. It does not
deploy EasyShell, initialize an account, or copy the Skill. Its password
input is `MCP_PASSWORD` (prefer this over `--pass`, which appears in process
arguments). Supply the actual account and API origin with `--user` and `--url`.
See the [MCP auto-install instructions](https://github.com/easyshell-ai/easyshell/tree/main/easyshell-mcp#auto-install)
for the source-build command and target selection. The installer writes the
password into the selected config and points at the running Node.js executable
and MCP build. Use the manual configuration above to keep the password in an
environment variable.

### Remote MCP transport

Use stdio unless you need to host the MCP process separately. For HTTP, the
source binary listens on loopback by default. If you need a non-loopback bind,
inject `MCP_AUTH_TOKEN` along with the EasyShell environment variables and
explicitly allow remote access:

```bash
MCP_ALLOWED_ORIGINS=https://mcp-ops.example.com \
  node /absolute/path/to/easyshell-mcp/dist/index.js --port 3000 --host 0.0.0.0 --allow-remote
```

Place this listener behind a TLS reverse proxy and limit direct access to the
listener. Have the proxy forward `Host: mcp-ops.example.com`; it must match
the host in `MCP_ALLOWED_ORIGINS`, including any non-default public port.
Configure remote clients for Streamable HTTP at
`https://mcp-ops.example.com/mcp`, sending
`Authorization: Bearer <MCP_AUTH_TOKEN>`. This token protects MCP itself;
all HTTP clients use the MCP process's configured EasyShell account for
operations and account-scoped reads. Lite also shares workflow records and
shared knowledge across active business accounts.
Follow the [MCP server transport guide](https://github.com/easyshell-ai/easyshell/tree/main/easyshell-mcp#streamable-http-and-legacy-sse)
for Host/Origin settings and older clients that require the legacy SSE
endpoint `/sse`. When the EasyShell backend is remote from MCP, its own
`EASYSHELL_URL` must also use HTTPS.
