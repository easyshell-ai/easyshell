#!/usr/bin/env bash
# Compatibility wrapper. The single supported update entry point is ../install.sh update.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
args=()
for arg in "$@"; do
  case "$arg" in
    --build) args+=(--build) ;;
    --help|-h) args+=(--help) ;;
    --*) : ;;
    *) : ;;
  esac
done
exec "$ROOT/install.sh" update "${args[@]}"
