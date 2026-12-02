package com.easyshell.server.service;

/** Generates the self-contained Linux installer served by the bootstrap endpoint. */
public final class AgentInstallScript {

    private AgentInstallScript() { }

    public static String render(String baseUrl, String token) {
        return """
                #!/usr/bin/env bash
                set -euo pipefail
                umask 077

                BOOTSTRAP_TOKEN=%s
                BASE_URL=%s
                ROOT=/opt/easyshell
                CONFIG="$ROOT/configs/agent.yaml"
                STATE="$ROOT/state"
                IDENTITY="$ROOT/identity"
                UNIT=/etc/systemd/system/easyshell-agent.service
                SERVICE=easyshell-agent.service

                fail() { printf 'easyshell install: %%s\\n' "$*" >&2; exit 1; }

                [ "$(id -u)" -eq 0 ] || fail "must run as root"
                [ "$(uname -s)" = Linux ] || fail "Linux is required"
                [ -d /run/systemd/system ] || fail "systemd is required"
                command -v curl >/dev/null 2>&1 || fail "curl is required"
                command -v sha256sum >/dev/null 2>&1 || fail "sha256sum is required"
                command -v systemctl >/dev/null 2>&1 || fail "systemctl is required"

                case "$(uname -m)" in
                  x86_64|amd64) ARCH=amd64 ;;
                  aarch64|arm64) ARCH=arm64 ;;
                  *) fail "unsupported architecture: $(uname -m)" ;;
                esac

                api() { curl -fsS --max-time 60 -H "X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN" "$@"; }
                json_string() {
                  printf '%%s' "$1" | sed -n 's/.*"'"$2"'":"\\([^"]*\\)".*/\\1/p' | head -n 1
                }
                json_number() {
                  printf '%%s' "$1" | sed -n 's/.*"'"$2"'":\\([-0-9][0-9]*\\).*/\\1/p' | head -n 1
                }
                json_bool() {
                  printf '%%s' "$1" | sed -n 's/.*"'"$2"'":\\(true\\|false\\).*/\\1/p' | head -n 1
                }

                CONFIG_JSON=$(api "$BASE_URL/api/v1/agent/bootstrap/config?arch=$ARCH") \\
                  || fail "bootstrap session was rejected or expired"
                MODE=$(json_string "$CONFIG_JSON" mode)
                OPERATION=$(json_string "$CONFIG_JSON" operation)
                FROM_MODE=$(json_string "$CONFIG_JSON" fromMode)
                AGENT_ID=$(json_string "$CONFIG_JSON" agentId)
                GENERATION=$(json_number "$CONFIG_JSON" generation)
                SERVER_URL=$(json_string "$CONFIG_JSON" serverUrl)
                ENROLLMENT_TOKEN=$(json_string "$CONFIG_JSON" enrollmentToken)
                ARTIFACT_SHA=$(json_string "$CONFIG_JSON" artifactSha256)
                ALLOW_INSECURE=$(json_bool "$CONFIG_JSON" allowInsecureHttp)

                [ -n "$MODE" ] || fail "invalid bootstrap config: mode missing"
                [ -n "$OPERATION" ] || fail "invalid bootstrap config: operation missing"
                [ -n "$AGENT_ID" ] || fail "invalid bootstrap config: agentId missing"
                [ -n "$SERVER_URL" ] || fail "invalid bootstrap config: serverUrl missing"
                [ -n "$ARTIFACT_SHA" ] || fail "server did not publish an artifact digest"
                case "$AGENT_ID" in *[!A-Za-z0-9_.:-]*) fail "invalid agent id" ;; esac
                case "$SERVER_URL" in http://*|https://*) ;; *) fail "invalid server URL" ;; esac

                if [ "$MODE" = "legacy" ]; then
                  [ "$OPERATION" = "INSTALL" ] || [ "$OPERATION" = "REINSTALL" ] || [ "$OPERATION" = "SWITCH_MODE" ] || [ "$OPERATION" = "MIGRATE_URL" ] || fail "invalid operation"
                elif [ "$MODE" = "bound" ]; then
                  [ -n "$GENERATION" ] || fail "invalid bound generation"
                  if [ "$OPERATION" != "REINSTALL" ]; then
                    [ -n "$ENROLLMENT_TOKEN" ] || fail "bound enrollment token missing; request a new command"
                  fi
                  [ "$OPERATION" = "INSTALL" ] || [ "$OPERATION" = "REINSTALL" ] || [ "$OPERATION" = "SWITCH_MODE" ] || [ "$OPERATION" = "REBIND" ] || fail "invalid operation"
                else
                  fail "invalid mode"
                fi

                case "$SERVER_URL" in
                  http://*)
                    printf 'easyshell install: WARNING: Agent traffic uses plain HTTP and can be intercepted.\\n' >&2
                    if [ "$MODE" = "bound" ]; then
                      printf 'easyshell install: WARNING: bound identity remains pinned, but plain HTTP is not confidential.\\n' >&2
                    fi
                    ;;
                esac

                if [ "$OPERATION" = "INSTALL" ]; then
                  if [ -e "$ROOT/easyshell-agent" ] || [ -e "$CONFIG" ] || [ -e "$UNIT" ]; then
                    fail "an existing installation was found; use the reinstall command instead"
                  fi
                  if systemctl list-unit-files --no-legend --no-pager "$SERVICE" 2>/dev/null | grep -q .; then
                    fail "an existing systemd unit was found; use the reinstall command instead"
                  fi
                fi

                if [ "$OPERATION" != "INSTALL" ]; then
                  # This command may have been chosen from a saved SSH credential whose
                  # endpoint is correct but whose local Agent is not the selected identity.
                  # Never stop or rewrite an installation before proving the expected ID.
                  [ -f "$CONFIG" ] || fail "existing Agent config missing; refusing to modify an unverified host"
                  EXISTING_AGENT_ID=$(awk '
                    /^[[:space:]]*id:[[:space:]]*/ {
                      sub(/^[[:space:]]*id:[[:space:]]*/, "", $0)
                      gsub(/"/, "", $0)
                      gsub(/[[:space:]]/, "", $0)
                      print
                      exit
                    }' "$CONFIG")
                  [ -n "$EXISTING_AGENT_ID" ] || fail "cannot verify local Agent ID; refusing to modify this host"
                  [ "$EXISTING_AGENT_ID" = "$AGENT_ID" ] || fail "local Agent ID mismatch; refusing to modify this host"
                  STAMP=$(date -u +%%Y%%m%%dT%%H%%M%%SZ)
                  BACKUP="$ROOT/backups/$STAMP"
                  mkdir -p "$BACKUP"
                  chmod 700 "$ROOT/backups" "$BACKUP"
                  if [ -f "$CONFIG" ]; then cp -a "$CONFIG" "$BACKUP/agent.yaml"; fi
                  if [ -f "$UNIT" ]; then cp -a "$UNIT" "$BACKUP/unit"; fi
                  if [ -f "$ROOT/easyshell-agent" ]; then cp -a "$ROOT/easyshell-agent" "$BACKUP/easyshell-agent"; fi
                  if [ -f "$STATE/bootstrap-token" ]; then cp -a "$STATE/bootstrap-token" "$BACKUP/bootstrap-token"; fi
                  if [ -f "$STATE/agent-token" ]; then cp -a "$STATE/agent-token" "$BACKUP/agent-token"; fi
                  if [ -f "$STATE/enrollment-token" ]; then cp -a "$STATE/enrollment-token" "$BACKUP/enrollment-token"; fi
                  if [ -d "$IDENTITY" ]; then cp -a "$IDENTITY" "$BACKUP/identity"; fi
                  if [ "$OPERATION" = "REBIND" ] || { [ "$OPERATION" = "SWITCH_MODE" ] && [ "$FROM_MODE" = "bound" ]; }; then
                    if [ -d "$IDENTITY" ]; then mv "$IDENTITY" "$BACKUP/identity-active"; fi
                    rm -f "$STATE/enrollment-token"
                  fi
                  printf 'easyshell install: previous Agent files backed up to %%s\\n' "$BACKUP" >&2
                fi

                mkdir -p "$ROOT/configs" "$STATE" "$IDENTITY"
                chmod 700 "$ROOT" "$ROOT/configs" "$STATE" "$IDENTITY"

                if systemctl is-active --quiet "$SERVICE"; then
                  systemctl stop "$SERVICE"
                fi

                TMP_DIR=$(mktemp -d)
                trap 'rm -rf "$TMP_DIR"' EXIT
                api -o "$TMP_DIR/easyshell-agent" "$BASE_URL/api/v1/agent/bootstrap/artifact?arch=$ARCH" \\
                  || fail "agent binary download failed"
                ACTUAL_SHA=$(sha256sum "$TMP_DIR/easyshell-agent" | cut -d' ' -f1)
                [ "$ACTUAL_SHA" = "$ARTIFACT_SHA" ] || fail "agent binary checksum mismatch"
                chmod 700 "$TMP_DIR/easyshell-agent"
                mv -f "$TMP_DIR/easyshell-agent" "$ROOT/easyshell-agent"
                chmod 700 "$ROOT/easyshell-agent"

                {
                  printf 'server:\\n  url: "%%s"\\n' "$SERVER_URL"
                  printf 'agent:\\n  id: "%%s"\\n  auth-mode: "%%s"\\n' "$AGENT_ID" "$MODE"
                  if [ "$MODE" = "legacy" ]; then
                    printf '  token-file: "%%s/agent-token"\\n' "$STATE"
                    printf '  bootstrap-token-file: "%%s/bootstrap-token"\\n' "$STATE"
                  else
                    printf '  identity-dir: "%%s"\\n' "$IDENTITY"
                    printf '  identity-server-url: "%%s"\\n' "$SERVER_URL"
                    printf '  generation: %%s\\n' "$GENERATION"
                    if [ -n "$ENROLLMENT_TOKEN" ]; then
                      printf '  enrollment-token-file: "%%s/enrollment-token"\\n' "$STATE"
                    fi
                    if [ "$ALLOW_INSECURE" = "true" ]; then
                      printf '  allow-insecure-http: true\\n'
                    else
                      printf '  allow-insecure-http: false\\n'
                    fi
                  fi
                  cat <<'YAML'
                  file:
                    enabled: true
                    root: /
                    allow-system-root: true
                    readonly: false
                heartbeat:
                  interval: 30
                metrics:
                  interval: 60
                log:
                  level: info
                YAML
                } > "$CONFIG"
                chmod 600 "$CONFIG"

                if [ "$MODE" = "legacy" ]; then
                  printf '%%s' "$BOOTSTRAP_TOKEN" > "$STATE/bootstrap-token"
                  chmod 600 "$STATE/bootstrap-token"
                elif [ -n "$ENROLLMENT_TOKEN" ]; then
                  printf '%%s' "$ENROLLMENT_TOKEN" > "$STATE/enrollment-token"
                  chmod 600 "$STATE/enrollment-token"
                fi

                cat > "$UNIT" <<'UNIT'
                [Unit]
                Description=EasyShell Agent
                After=network-online.target
                Wants=network-online.target

                [Service]
                Type=simple
                ExecStart=/opt/easyshell/easyshell-agent --config /opt/easyshell/configs/agent.yaml
                WorkingDirectory=/opt/easyshell
                Restart=always
                RestartSec=10

                [Install]
                WantedBy=multi-user.target
                UNIT
                chmod 644 "$UNIT"

                systemctl daemon-reload
                systemctl enable "$SERVICE"
                systemctl restart "$SERVICE"
                systemctl is-active --quiet "$SERVICE" \\
                  || fail "Agent service did not start; inspect: journalctl -u $SERVICE"

                if [ "$OPERATION" = "REINSTALL" ]; then
                  api -X POST "$BASE_URL/api/v1/agent/bootstrap/complete" >/dev/null 2>&1 || true
                fi
                printf 'easyshell install: Agent started (mode=%%s operation=%%s).\\n' "$MODE" "$OPERATION"
                """.formatted(shellQuote(token), shellQuote(baseUrl));
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
