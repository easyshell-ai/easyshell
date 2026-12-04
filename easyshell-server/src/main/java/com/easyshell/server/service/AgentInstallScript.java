package com.easyshell.server.service;

/** Generates the self-contained Linux installer served by the bootstrap endpoint. */
public final class AgentInstallScript {

    private AgentInstallScript() { }

    static String checkServerCommand(String origin) {
        return healthCheck(shellQuote(origin + "/api/health"));
    }

    private static String healthCheck(String quotedUrl) {
        return "health=$(curl -q -fsS --max-redirs 0 --connect-timeout 5 --max-time 10 --max-filesize 16384"
                + " --write-out ':%{http_code}' -- " + quotedUrl + ")"
                + " && case \"$health\" in *:200) printf '%s\\n' \"${health%:200}\""
                + " | grep -Eq '\"data\"[[:space:]]*:[[:space:]]*\"EasyShell Server is running\"' ;; *) false ;; esac";
    }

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

                api() { curl -q -fsS --max-time 60 -H "X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN" "$@"; }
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
                SESSION_ID=$(json_string "$CONFIG_JSON" sessionId)

                [ -n "$MODE" ] || fail "invalid bootstrap config: mode missing"
                [ -n "$OPERATION" ] || fail "invalid bootstrap config: operation missing"
                [ -n "$AGENT_ID" ] || fail "invalid bootstrap config: agentId missing"
                [ -n "$SERVER_URL" ] || fail "invalid bootstrap config: serverUrl missing"
                [ -n "$ARTIFACT_SHA" ] || fail "server did not publish an artifact digest"
                case "$AGENT_ID" in *[!A-Za-z0-9_.:-]*) fail "invalid agent id" ;; esac
                case "$SERVER_URL" in http://*|https://*) ;; *) fail "invalid server URL" ;; esac

                if [ "$OPERATION" = "MIGRATE_URL" ]; then
                  migration_decision() {
                    curl -q -fsS --connect-timeout 2 --max-time 4 -X POST \\
                      -H "X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN" "$BASE_URL/api/v1/agent/bootstrap/migration-failed?settled=${1:-false}"
                  }
                  migration_failed() { migration_decision "${1:-false}" >/dev/null 2>&1 || true; }
                  trap migration_failed EXIT
                  %s || fail "new address failed the EasyShell health check; existing configuration was kept"
                  MIGRATION_PROOF=$(json_string "$CONFIG_JSON" migrationProof)
                  [ -n "$MIGRATION_PROOF" ] || fail "missing address change proof"
                  proof=$(curl -q -fsS --connect-timeout 5 --max-time 10 --max-filesize 4096 -- \
                    "$SERVER_URL/api/v1/agent/bootstrap/migration-proof?id=$SESSION_ID") \
                    || fail "new address does not reach the current EasyShell instance"
                  [ "$proof" = "$MIGRATION_PROOF" ] || fail "new address does not reach the current EasyShell instance"
                fi

                if [ "$MODE" = "legacy" ]; then
                  [ "$OPERATION" = "INSTALL" ] || [ "$OPERATION" = "REINSTALL" ] || [ "$OPERATION" = "SWITCH_MODE" ] || [ "$OPERATION" = "MIGRATE_URL" ] || [ "$OPERATION" = "REBIND" ] || fail "invalid operation"
                elif [ "$MODE" = "bound" ]; then
                  [ -n "$GENERATION" ] || fail "invalid bound generation"
                  if [ "$OPERATION" != "REINSTALL" ] && [ "$OPERATION" != "MIGRATE_URL" ]; then
                    [ -n "$ENROLLMENT_TOKEN" ] || fail "bound enrollment token missing; request a new command"
                  fi
                  [ "$OPERATION" = "INSTALL" ] || [ "$OPERATION" = "REINSTALL" ] || [ "$OPERATION" = "SWITCH_MODE" ] || [ "$OPERATION" = "REBIND" ] || [ "$OPERATION" = "MIGRATE_URL" ] || fail "invalid operation"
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

                TMP_DIR=$(mktemp -d)
                if [ "$OPERATION" = MIGRATE_URL ]; then
                  trap 'rm -rf -- "$TMP_DIR"; migration_failed true' EXIT
                else
                  trap 'rm -rf "$TMP_DIR"' EXIT
                fi
                api -o "$TMP_DIR/easyshell-agent" "$BASE_URL/api/v1/agent/bootstrap/artifact?arch=$ARCH" \\
                  || fail "agent binary download failed"
                ACTUAL_SHA=$(sha256sum "$TMP_DIR/easyshell-agent" | cut -d' ' -f1)
                [ "$ACTUAL_SHA" = "$ARTIFACT_SHA" ] || fail "agent binary checksum mismatch"

                if [ "$OPERATION" = "INSTALL" ]; then
                  if [ -e "$ROOT/easyshell-agent" ] || [ -e "$CONFIG" ] || [ -e "$UNIT" ]; then
                    fail "an existing installation was found; use the reinstall command instead"
                  fi
                  if systemctl list-unit-files --no-legend --no-pager "$SERVICE" 2>/dev/null | grep -q .; then
                    fail "an existing systemd unit was found; use the reinstall command instead"
                  fi
                fi

                if [ "$OPERATION" != "INSTALL" ]; then
                  private_dir() {
                    [ -d "$1" ] && [ "$(realpath -e -- "$1")" = "$1" ] \
                      && [ "$(stat -c %%u "$1")" = 0 ] && [ $((0$(stat -c %%a "$1") & 022)) -eq 0 ]
                  }
                  private_file() {
                    [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -c %%u:%%a:%%h "$1")" = 0:600:1 ]
                  }
                  replace_file() {
                    local temporary
                    temporary=$(mktemp "${2}.lifecycle.XXXXXX") || return
                    cp -p -- "$1" "$temporary" && mv -fT -- "$temporary" "$2"
                  }
                  acknowledge_local_start() {
                    local binary config unit reply pid running
                    systemctl is-active --quiet "$SERVICE" || return
                    pid=$(systemctl show -p MainPID "$SERVICE" | sed -n 's/^MainPID=//p') || return
                    case "$pid" in ''|0|*[!0-9]*) return 1 ;; esac
                    running=$(sha256sum -- "/proc/$pid/exe" | cut -d' ' -f1) || return
                    [ "$running" = "$ARTIFACT_SHA" ] || return 1
                    binary=$(sha256sum -- "$ROOT/easyshell-agent" | cut -d' ' -f1) || return
                    [ "$binary" = "$ARTIFACT_SHA" ] || return 1
                    config=$(sha256sum -- "$CONFIG" | cut -d' ' -f1) || return
                    unit=$(sha256sum -- "$UNIT" | cut -d' ' -f1) || return
                    reply=$(api -X POST -H "X-EasyShell-Binary-Sha256: $binary" -H "X-EasyShell-Config-Sha256: $config" \
                      -H "X-EasyShell-Unit-Sha256: $unit" "$BASE_URL/api/v1/agent/bootstrap/complete") || return
                    [ "$(json_number "$reply" code)" = 200 ]
                  }
                  private_dir "$ROOT" && private_dir "$ROOT/configs" && private_file "$CONFIG" \
                    && [ -f "$ROOT/easyshell-agent" ] && [ ! -L "$ROOT/easyshell-agent" ] \
                    && [ "$(stat -c %%u "$ROOT/easyshell-agent")" = 0 ] \
                    && [ -f "$UNIT" ] && [ ! -L "$UNIT" ] && [ "$(stat -c %%u "$UNIT")" = 0 ] \
                    && [ "$(systemctl show -p FragmentPath "$SERVICE" | sed -n 's/^FragmentPath=//p')" = "$UNIT" ] \
                    || fail "unsafe existing Agent installation"
                  chmod 700 "$TMP_DIR/easyshell-agent"
                  http_args=()
                  if [ "$ALLOW_INSECURE" = true ]; then http_args=(-migration-allow-http); fi
                  "$TMP_DIR/easyshell-agent" -config "$CONFIG" -stage-lifecycle "$OPERATION" \
                    -lifecycle-agent-id "$AGENT_ID" -lifecycle-from-mode "$FROM_MODE" -migration-mode "$MODE" \
                    -lifecycle-generation "${GENERATION:-0}" -migration-stage "$TMP_DIR" "${http_args[@]}" \
                    || fail "existing configuration does not match the confirmed operation"
                  PROOF_FILE="$ROOT/configs/.lifecycle-reconnect"
                  printf '%%s' "$BOOTSTRAP_TOKEN" | sha256sum | cut -d' ' -f1 > "$TMP_DIR/reconnect"
                  if [ -e "$PROOF_FILE" ] || [ -L "$PROOF_FILE" ]; then
                    private_file "$PROOF_FILE" || fail "unsafe reconnect marker"
                    cp -p -- "$PROOF_FILE" "$TMP_DIR/previous-reconnect"
                  fi
                  LOCK="$ROOT/.operation-lock"
                  if ! mkdir -m 700 -- "$LOCK"; then
                    trap 'rm -rf -- "$TMP_DIR"; migration_failed false' EXIT
                    migration_failed false
                    fail "another operation is active or needs reconciliation"
                  fi
                  release_lock() { rmdir -- "$LOCK"; }
                  trap 'release_lock; rm -rf -- "$TMP_DIR"; migration_failed true' EXIT

                  if [ "$OPERATION" = "MIGRATE_URL" ]; then
                    trap 'release_lock; rm -rf -- "$TMP_DIR"; migration_failed' EXIT
                    "$TMP_DIR/easyshell-agent" -config "$CONFIG" -stage-migration-url "$SERVER_URL" -migration-mode "$MODE" \
                      -migration-session "$SESSION_ID" -migration-stage "$TMP_DIR" "${http_args[@]}" \
                      || fail "could not stage new configuration"
                    PIN=
                    if [ "$MODE" = bound ]; then
                      PIN_DIR=$(<"$TMP_DIR/identity-dir")
                      PIN="$PIN_DIR/ownership.json"
                      private_dir "$PIN_DIR" && private_file "$PIN" \
                        || fail "existing bound identity pin is not a private regular file"
                      cp -p -- "$PIN" "$TMP_DIR/previous-pin"
                    fi
                    cp -p -- "$CONFIG" "$TMP_DIR/previous-config"
                    cp -p -- "$ROOT/easyshell-agent" "$TMP_DIR/previous-agent"
                    rollback() {
                      trap - EXIT
                      decision=$(migration_decision) || decision=
                      if [ "$decision" = COMPLETED ]; then
                        release_lock
                        rm -rf -- "$TMP_DIR"
                        exit 0
                      fi
                      if [ "$decision" != FAILED ] && [ "$decision" != CANCELLED ]; then
                        printf 'easyshell install: result uncertain; backup retained at %%s\\n' "$TMP_DIR" >&2
                        exit 1
                      fi
                      if systemctl stop "$SERVICE" \
                        && replace_file "$TMP_DIR/previous-config" "$CONFIG" \
                        && replace_file "$TMP_DIR/previous-agent" "$ROOT/easyshell-agent" \
                        && { [ -z "$PIN" ] || replace_file "$TMP_DIR/previous-pin" "$PIN"; } \
                        && { if [ -f "$TMP_DIR/previous-reconnect" ]; then
                               replace_file "$TMP_DIR/previous-reconnect" "$PROOF_FILE"
                             else rm -f -- "$PROOF_FILE"; fi; } \
                        && systemctl start "$SERVICE" \
                        && systemctl is-active --quiet "$SERVICE"; then
                        if release_lock; then
                          rm -rf -- "$TMP_DIR"
                          migration_failed true
                        fi
                      else
                        printf 'easyshell install: rollback failed; backup retained at %%s\\n' "$TMP_DIR" >&2
                      fi
                    }
                    trap rollback EXIT
                    trap 'exit 1' HUP INT TERM
                    systemctl stop "$SERVICE" || fail "could not stop existing Agent"
                    replace_file "$TMP_DIR/agent.yaml" "$CONFIG"
                    replace_file "$TMP_DIR/easyshell-agent" "$ROOT/easyshell-agent"
                    if [ -n "$PIN" ]; then replace_file "$TMP_DIR/ownership.json" "$PIN"; fi
                    replace_file "$TMP_DIR/reconnect" "$PROOF_FILE"
                    systemctl start "$SERVICE"
                    systemctl is-active --quiet "$SERVICE" || fail "Agent service did not start"
                    acknowledge_local_start || fail "local Agent start was not accepted by the server"
                    for ((attempt=0; attempt<12; attempt++)); do
                      status=$(curl -q -fsS --connect-timeout 2 --max-time 3 \
                        -H "X-EasyShell-Bootstrap: $BOOTSTRAP_TOKEN" \
                        "$BASE_URL/api/v1/agent/bootstrap/migration-status") || status=
                      if [ "$status" = COMPLETED ]; then
                        trap 'release_lock; rm -rf -- "$TMP_DIR"' EXIT
                        printf 'easyshell install: Agent connected at the new address.\\n'
                        exit 0
                      fi
                      [ "$status" != FAILED ] && [ "$status" != CANCELLED ] || break
                      sleep 2
                    done
                    fail "Agent did not reconnect; restoring the previous address"
                  fi
                  if [ ! -e "$ROOT/backups" ]; then mkdir -m 700 -- "$ROOT/backups"; fi
                  private_dir "$ROOT/backups" || fail "unsafe backup directory"
                  BACKUP=$(mktemp -d "$ROOT/backups/lifecycle.XXXXXX")
                  cp -p -- "$CONFIG" "$ROOT/easyshell-agent" "$BACKUP/"
                  if [ "$MODE" = legacy ]; then
                    SECRET_PATH=$(<"$TMP_DIR/bootstrap-path")
                    printf '%%s' "$BOOTSTRAP_TOKEN" > "$TMP_DIR/bootstrap"
                  elif [ -n "$ENROLLMENT_TOKEN" ]; then
                    SECRET_PATH=$(<"$TMP_DIR/enrollment-path")
                    printf '%%s' "$ENROLLMENT_TOKEN" > "$TMP_DIR/bootstrap"
                    IDENTITY=$(<"$TMP_DIR/identity-dir")
                    private_dir "$(dirname -- "$IDENTITY")" || fail "unsafe identity parent directory"
                    if [ -e "$IDENTITY" ] || [ -L "$IDENTITY" ]; then
                      private_dir "$IDENTITY" && [ "$(stat -c %%a "$IDENTITY")" = 700 ] \
                        || fail "unsafe bound identity directory"
                    fi
                  else
                    SECRET_PATH=
                  fi
                  if [ -n "$SECRET_PATH" ]; then
                    private_dir "$(dirname -- "$SECRET_PATH")" || fail "unsafe credential file parent"
                    if [ -e "$SECRET_PATH" ] || [ -L "$SECRET_PATH" ]; then
                      private_file "$SECRET_PATH" || fail "unsafe credential file"
                    fi
                  fi
                  printf 'easyshell install: previous Agent files backed up to %%s\\n' "$BACKUP" >&2
                  systemctl stop "$SERVICE"
                  if [ "$MODE" = bound ] && [ -n "$ENROLLMENT_TOKEN" ]; then
                    if [ -d "$IDENTITY" ]; then mv -T -- "$IDENTITY" "$BACKUP/identity-active"; fi
                    mkdir -m 700 -- "$IDENTITY"
                  fi
                  if [ -f "$TMP_DIR/agent.yaml" ]; then replace_file "$TMP_DIR/agent.yaml" "$CONFIG"; fi
                  if [ -n "$SECRET_PATH" ]; then replace_file "$TMP_DIR/bootstrap" "$SECRET_PATH"; fi
                  replace_file "$TMP_DIR/easyshell-agent" "$ROOT/easyshell-agent"
                  replace_file "$TMP_DIR/reconnect" "$PROOF_FILE"
                  systemctl start "$SERVICE"
                  systemctl is-active --quiet "$SERVICE" || fail "Agent service did not start"
                  acknowledge_local_start \
                    || fail "local Agent started, but server acknowledgement was unavailable"
                  printf 'easyshell install: local Agent started; check the session for authenticated reconnect.\\n'
                  exit 0
                fi

                mkdir -p "$ROOT/configs" "$STATE" "$IDENTITY"
                chmod 700 "$ROOT" "$ROOT/configs" "$STATE" "$IDENTITY"

                if systemctl is-active --quiet "$SERVICE"; then
                  systemctl stop "$SERVICE"
                fi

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
                chmod 600 "$UNIT"

                systemctl daemon-reload
                systemctl enable "$SERVICE"
                systemctl restart "$SERVICE"
                systemctl is-active --quiet "$SERVICE" \\
                  || fail "Agent service did not start; inspect: journalctl -u $SERVICE"

                printf 'easyshell install: Agent started (mode=%%s operation=%%s).\\n' "$MODE" "$OPERATION"
                """.formatted(shellQuote(token), shellQuote(baseUrl), healthCheck("\"$SERVER_URL/api/health\""));
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
