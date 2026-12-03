package com.easyshell.server.service;

/** Generates the manual uninstall command for Agents without a proven managed SSH link. */
public final class HostUninstallCommand {
    private HostUninstallCommand() {
    }

    public static String render(String agentId) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new IllegalArgumentException("INVALID_AGENT_ID");
        }
        return """
                #!/usr/bin/env bash
                set -euo pipefail
                umask 077

                [ "$(id -u)" -eq 0 ] || { echo "run this command as root" >&2; exit 1; }
                ROOT=/opt/easyshell
                UNIT=/etc/systemd/system/easyshell-agent.service
                EXPECT=__AGENT_ID__
                CFG="$ROOT/configs/agent.yaml"

                [ -d "$ROOT" ] && [ ! -L "$ROOT" ] && [ "$(stat -c %u:%a "$ROOT")" = 0:700 ] \
                  || { echo "unexpected /opt/easyshell ownership or mode; refusing to modify this host" >&2; exit 1; }
                [ -f "$CFG" ] && [ ! -L "$CFG" ] && [ "$(stat -c %u:%a "$CFG")" = 0:600 ] \
                  || { echo "unexpected Agent config ownership or mode; refusing to modify this host" >&2; exit 1; }
                ACTUAL=$(awk '
                  /^[[:space:]]*id:[[:space:]]*/ {
                    sub(/^[[:space:]]*id:[[:space:]]*/, "", $0)
                    gsub(/"/, "", $0)
                    gsub(/[[:space:]]/, "", $0)
                    print
                    exit
                  }' "$CFG")
                [ "$ACTUAL" = "$EXPECT" ] || {
                  echo "local Agent ID mismatch; refusing to modify this host" >&2
                  exit 1
                }

                systemctl stop easyshell-agent.service 2>/dev/null || true
                systemctl disable easyshell-agent.service 2>/dev/null || true
                if pgrep -x easyshell-agent >/dev/null; then
                  echo "Agent process is still running; refusing to remove files" >&2
                  exit 1
                fi

                STAMP=$(date -u +%Y%m%dT%H%M%SZ)
                BACKUP="/opt/easyshell.removed-$STAMP"
                [ ! -e "$BACKUP" ] || { echo "backup path already exists: $BACKUP" >&2; exit 1; }
                if [ -d "$ROOT" ] && [ ! -L "$ROOT" ]; then mv -T -- "$ROOT" "$BACKUP"; fi
                if [ -f "$UNIT" ] && [ ! -L "$UNIT" ]; then
                  MODE=$(stat -c %a "$UNIT")
                  [ "$(stat -c %u "$UNIT")" = 0 ] && { [ "$MODE" = 600 ] || [ "$MODE" = 644 ]; } \
                    || { echo "unexpected unit ownership or mode; refusing to remove it" >&2; exit 1; }
                  mv -T -- "$UNIT" "$UNIT.removed-$STAMP"
                fi
                systemctl daemon-reload
                echo "Agent uninstalled. Files preserved at $BACKUP"
                """.replace("__AGENT_ID__", shellQuote(agentId));
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }
}
