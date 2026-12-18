#!/usr/bin/env bash
# Verify that an interrupted fresh install resumes instead of refusing, and
# that a completed install is treated as an idempotent start. Uses a fake
# Docker CLI, so it does not touch the local daemon.
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-resume-test.XXXXXX")
work=$(realpath "$work")
trap 'rm -rf -- "$work"' EXIT

mkdir -p "$work/bin" "$work/root/scripts" "$work/home"
cp "$root/install.sh" "$work/root/"
cp "$root/scripts/easyshell-cli.sh" "$work/root/scripts/"
export HOME="$work/home" XDG_STATE_HOME="$work/home/state" LANG=C
printf 'EASHELL_VERSION=2.0.2\nWEB_PORT=28880\nSERVER_PORT=28080\nMYSQL_PORT=23306\nREDIS_PORT=26379\n' > "$work/root/.env"
cp "$root/docker-compose.yml" "$work/root/docker-compose.yml"

cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
printf 'docker %s\n' "$*" >> "$MOCK_LOG"
case "$*" in
  'info --format {{.ID}}') echo fake-engine; exit 0 ;;
  *'config --format json')
    echo '{"name":"root","services":{"easyshell-server":{"container_name":"easyshell-server"}}}'
    exit 0 ;;
  'volume ls '*) exit 0 ;;
esac
if [[ "$1" == inspect && "$2" == -f ]]; then
  case "$*" in
    *"ps -q"*) printf 'fake-container\n' ;;
    *"--all --quiet"*) printf 'fake-exited\n' ;;
    *State.Status*) case "$*" in *fake-exited*) printf 'exited\n' ;; *) printf '%s\n' "${MOCK_STATUS:-running}" ;; esac ;;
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
printf 'curl %s\n' "$*" >> "$MOCK_LOG"
case "$*" in
  *actuator/health*)
    [[ "$*" == *'%{http_code}'* ]] || exit 99
    printf '%s\n%s' "$BODY" "$CODE"
    exit "$TRANSPORT" ;;
  *:28880/) exit "$WEB_RC" ;;
  *) exit 98 ;;
esac
MOCK
chmod +x "$work/bin/curl"

export PATH="$work/bin:/usr/bin:/bin" MOCK_LOG="$work/log"
# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"
record_instance() { :; }
ROOT="$work/root"
SYSTEM_STATE_FILE="$work/system-state"
EASHELL_CLI_TARGET="$work/bin/easyshell"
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

# Exercise the exact upgrade wait loop, with a single attempt and no real sleep.
seq() { printf '1\n'; }
sleep() { :; }
probe() {
  local expected=$1 actual=failed
  export BODY=$2 CODE=${3:-200} TRANSPORT=${4:-0} WEB_RC=${5:-0}
  : > "$MOCK_LOG"
  if wait_all > "$work/probe" 2>&1; then actual=ready; fi
  [[ "$actual" == "$expected" ]] || { cat "$work/probe" "$MOCK_LOG"; exit 1; }
  grep -q 'curl .*:28080/actuator/health' "$MOCK_LOG"
  if [[ "$actual" == ready || "$WEB_RC" != 0 ]]; then
    grep -q 'curl .*:28880/' "$MOCK_LOG"
  elif grep -q 'curl .*:28880/' "$MOCK_LOG"; then
    exit 1
  fi
}
probe ready '{"status":"UP"}'
probe ready $'{\n  "details": {"status":"DOWN"}, "status" : "UP"\n}'
probe failed '{"status":"DOWN","db":{"status":"UP"}}'
probe failed '{"db":{"status":"UP"}}'
probe failed '[{"status":"UP"}]'
probe failed '{"status":"UP"} trailing'
probe failed '{"status":"DOWN","status":"UP"}'
probe failed '{"status":"UP","detail":NaN}'
probe failed '{"status":"up"}'
probe failed '{"status":true}'
probe failed 'not JSON'
probe failed '{"status":"UP"}' 000
probe failed '{"status":"UP"}' 302
probe failed '{"status":"UP"}' 503
probe failed '{"status":"UP"}' 200 7
probe failed '{"status":"UP"}' 200 0 7
: > "$MOCK_LOG"
if MOCK_STATUS=unhealthy wait_all > "$work/probe" 2>&1 || grep -q '^curl ' "$MOCK_LOG"; then
  printf 'FAIL container failure did not block HTTP probes\n' >&2
  exit 1
fi
printf 'PASS upgrade health requires HTTP 200, top-level UP and a working web endpoint\n'
