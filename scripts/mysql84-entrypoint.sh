#!/bin/sh
# Refuse to open a pre-8.4 data directory in place. In-place upgrades cannot be rolled back
# and older 1.1.2 images may start below the MySQL-supported 8.0.37 upgrade floor.
set -eu
DATA_DIR="${MYSQL_DATA_DIR:-/var/lib/mysql}"
MARKER="$DATA_DIR/.easyshell-mysql84"
if [ -d "$DATA_DIR/mysql" ] && [ ! -f "$MARKER" ]; then
  echo "ERROR: existing pre-8.4 MySQL data directory detected." >&2
  echo "Run scripts/upgrade.sh (backup, new 8.4 volume, import and verification); do not use docker compose up." >&2
  exit 1
fi
if [ ! -d "$DATA_DIR/mysql" ]; then
  : > "$MARKER"
fi
exec /usr/local/bin/docker-entrypoint.sh "$@"
