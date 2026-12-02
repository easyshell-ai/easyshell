#!/usr/bin/env bash
# Verify that the default uninstall is destructive and removes the installation,
# while --keep-data removes only containers. Uses a fake Docker CLI.
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-uninstall-test.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

mkdir -p "$work/bin" "$work/root" "$work/state"
printf 'COMPOSE_PROJECT_NAME=easyshell_test\nEASHELL_VERSION=2.0.2\n' > "$work/root/.env"
printf 'services: {}\n' > "$work/root/docker-compose.yml"
printf '%s\n' '#!/bin/sh' '# EasyShell command line interface. Installed by install.sh' > "$work/bin/easyshell"
chmod +x "$work/bin/easyshell"

cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
printf 'docker %s\n' "$*" >> "$MOCK_LOG"
case "$*" in
  *"compose"*"config --images"*)
    printf '%s\n' \
      'laolupaojiao/easyshell-server:2.0.2' \
      'laolupaojiao/easyshell-web:2.0.2' \
      'mysql:8.4.13@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' ;;
  "volume ls"*) printf '%s\n' 'easyshell_test_mysql84_data' ;;
  "network ls"*) printf '%s\n' 'easyshell_test_default' ;;
  "image inspect"*)
    image="${*: -1}"
    printf 'sha256:%s\n' "${image//[^a-zA-Z0-9]/}" ;;
  "ps -aq"*) ;;
  "image rm"*|"volume rm"*|"network rm"*) ;;
esac
exit 0
MOCK
chmod +x "$work/bin/docker"

export PATH="$work/bin:/usr/bin:/bin" MOCK_LOG="$work/docker.log"
unset EASHELL_CLI_TARGET
# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"
ROOT="$work/root"
STATE_DIR="$work/state"
STATE_FILE="$STATE_DIR/install-dir"
EASHELL_CLI_TARGET="$work/bin/easyshell"
COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
PROJECT=""
ASSUME_YES=1
printf '%s\n' "$ROOT" > "$STATE_FILE"

( handle_uninstall ) > "$work/full.out" 2>&1 || { cat "$work/full.out"; fail 'full uninstall failed'; }
[[ ! -e "$ROOT" ]] || fail 'full uninstall kept the installation directory'
[[ ! -e "$EASHELL_CLI_TARGET" ]] || fail 'full uninstall kept the easyshell command'
[[ ! -e "$STATE_FILE" ]] || fail 'full uninstall kept the install state'
grep -q 'compose.*down --volumes --remove-orphans' "$MOCK_LOG" || fail 'full uninstall did not remove volumes'
grep -q 'volume rm.*easyshell_test_mysql84_data' "$MOCK_LOG" || fail 'full uninstall did not remove left-over volumes'
grep -q 'network rm.*easyshell_test_default' "$MOCK_LOG" || fail 'full uninstall did not remove left-over networks'
grep -q 'image rm' "$MOCK_LOG" || fail 'full uninstall did not remove images'
printf 'PASS full uninstall removes everything\n'

mkdir -p "$work/keep-root" "$work/keep-state"
printf 'COMPOSE_PROJECT_NAME=easyshell_keep\n' > "$work/keep-root/.env"
printf 'services: {}\n' > "$work/keep-root/docker-compose.yml"
printf '%s\n' '#!/bin/sh' '# EasyShell command line interface. Installed by install.sh' > "$work/keep-cli"
chmod +x "$work/keep-cli"
: > "$MOCK_LOG"
ROOT="$work/keep-root"
STATE_DIR="$work/keep-state"
STATE_FILE="$STATE_DIR/install-dir"
EASHELL_CLI_TARGET="$work/keep-cli"
COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
KEEP_DATA=1
printf '%s\n' "$ROOT" > "$STATE_FILE"
( handle_uninstall ) > "$work/keep.out" 2>&1 || { cat "$work/keep.out"; fail 'keep-data uninstall failed'; }
[[ -f "$ROOT/.env" ]] || fail 'keep-data removed the installation'
[[ -f "$EASHELL_CLI_TARGET" ]] || fail 'keep-data removed the CLI'
grep -q 'compose.*down --remove-orphans' "$MOCK_LOG" || fail 'keep-data did not remove containers'
if grep -q 'compose.*down --volumes' "$MOCK_LOG"; then fail 'keep-data removed volumes'; fi
printf 'PASS keep-data uninstall removes only containers\n'
