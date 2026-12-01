#!/usr/bin/env bash
# Verify that an interrupted fresh install resumes instead of refusing, and
# that a completed install is treated as an idempotent start. Uses a fake
# Docker CLI, so it does not touch the local daemon.
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-resume-test.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

mkdir -p "$work/bin" "$work/root"
printf 'EASHELL_VERSION=2.0.2\nWEB_PORT=28880\nSERVER_PORT=28080\nMYSQL_PORT=23306\nREDIS_PORT=26379\n' > "$work/root/.env"
cp "$root/docker-compose.yml" "$work/root/docker-compose.yml"

cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
printf 'docker %s\n' "$*" >> "$MOCK_LOG"
if [[ "$1" == inspect && "$2" == -f ]]; then
  case "$*" in
    *"ps -q"*) printf 'fake-container\n' ;;
    *"--all --quiet"*) printf 'fake-exited\n' ;;
    *State.Status*) case "$*" in *fake-exited*) printf 'exited\n' ;; *) printf 'running\n' ;; esac ;;
    *State.ExitCode*) printf '0\n' ;;
    *State.Health*|*State.Running*) printf 'running\n' ;;
  esac
  exit 0
fi
if [[ "$1" == inspect || "$1" == volume ]]; then exit 1; fi
case "$*" in
  *"compose"*"ps"*"--all"*"--quiet"*) printf 'fake-exited\n' ;;
  *"compose"*"ps"*"-q"*) printf 'fake-container\n' ;;
esac
exit 0
MOCK
chmod +x "$work/bin/docker"
cat > "$work/bin/curl" <<'MOCK'
#!/usr/bin/env bash
case "$*" in *actuator/health*) printf '{"status":"UP"}\n' ;; esac
exit 0
MOCK
chmod +x "$work/bin/curl"

export PATH="$work/bin:/usr/bin:/bin" MOCK_LOG="$work/log"
# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"
record_instance() { :; }
ROOT="$work/root"
COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
HEALTH_TIMEOUT=1
# Keep the test independent of the developer machine's free disk space.
df() { printf 'Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/fake 10000000 0 9000000 0%% /\n'; }

( fresh_install ) > "$work/output" 2>&1 || { cat "$work/output"; exit 1; }
grep -q 'interrupted installation detected' "$work/output" || { cat "$work/output"; exit 1; }
grep -q 'compose.*pull' "$MOCK_LOG" || { cat "$MOCK_LOG"; exit 1; }
grep -q 'compose.*up' "$MOCK_LOG" || { cat "$MOCK_LOG"; exit 1; }
printf 'PASS interrupted install resumes\n'

: > "$MOCK_LOG"
printf '2.0.2\n' > "$ROOT/.easyshell-installed"
( fresh_install ) > "$work/output" 2>&1 || { cat "$work/output"; exit 1; }
grep -q 'EasyShell is installed; checking and starting' "$work/output" || { cat "$work/output"; exit 1; }
grep -q 'compose.*up' "$MOCK_LOG" || { cat "$MOCK_LOG"; exit 1; }
printf 'PASS completed install is idempotent\n'
