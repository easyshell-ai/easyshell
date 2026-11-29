#!/usr/bin/env bash
# Compatibility wrapper. Use ../install.sh for install, update, status and uninstall.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
args=()
for arg in "$@"; do
  case "$arg" in
    --down) args+=(uninstall) ;;
    *) args+=("$arg") ;;
  esac
done
exec "$ROOT/install.sh" "${args[@]}"
