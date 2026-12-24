#!/usr/bin/env bash
# Guarded in-place upgrade for existing Compose installs. The simple user entry is
# ../install.sh update; this script is the maintenance/backup/fixed-image path used
# by release automation and by operators who need an explicit rollback point.
# It intentionally keeps: --maintenance-confirmed, a private backup directory,
# fixed image tags/digests, and --dry-run preflight.
set +x
set -Eeuo pipefail
source "$(dirname "$0")/backup-common.sh"
trap failure EXIT
parse_args "$@"
for image in "$server_image" "$web_image" "$sandbox_image"; do
  fixed_image "$image" || die 'explicit server/web/Sandbox semantic version tags or sha256 digests required (no latest)'
done
export EASYSHELL_SERVER_IMAGE="$server_image" EASYSHELL_WEB_IMAGE="$web_image" EASYSHELL_CODE_SANDBOX_IMAGE="$sandbox_image"
preflight
clock_tool="$(dirname "$0")/upgrade_clock.py"
# An older installer runs this bundle's updater against the installed Compose files.
# Forward only missing settings; never replace a site's explicit service overrides.
clock_settings() {
  dc config --format json 2>/dev/null | python3 -I -c '
import json,sys
env=json.load(sys.stdin)["services"]["easyshell-server"].get("environment", {})
print(json.dumps(env.get("EASYSHELL_STORAGE_OFFSET")))
print("EASYSHELL_MAINTENANCE_ZONE" in env)
' 2>/dev/null
}
verify_clock() {
  local settings offset persisted mode=check
  settings=$(clock_settings) || die 'cannot resolve EASYSHELL_STORAGE_OFFSET'
  if [[ ${settings%%$'\n'*} == null || ${settings##*$'\n'} == False ]]; then
    clock_override=$'services:\n  easyshell-server:\n    environment:'
    if [[ ${settings%%$'\n'*} == null ]]; then
      clock_override+=$'\n      EASYSHELL_STORAGE_OFFSET:'
    fi
    if [[ ${settings##*$'\n'} == False ]]; then
      clock_override+=$'\n      EASYSHELL_MAINTENANCE_ZONE: ${EASYSHELL_MAINTENANCE_ZONE:-UTC}'
    fi
    settings=$(clock_settings) || die 'cannot forward EASYSHELL_STORAGE_OFFSET'
  fi
  offset=${settings%%$'\n'*}
  persisted=$(unset EASYSHELL_STORAGE_OFFSET; clock_settings) || die 'cannot verify persistent EASYSHELL_STORAGE_OFFSET'
  [[ "$offset" == "${persisted%%$'\n'*}" ]] || die 'persist EASYSHELL_STORAGE_OFFSET in the installation .env before upgrading; shell-only overrides cannot survive recreation'
  if ((maintenance && !dry_run)); then mode=apply; fi
  pending_clock=$(python3 -I "$clock_tool" resolve "$mysql" "$db" "$server" "$offset" "$mode") || die 'storage clock verification failed'
  if [[ -n "$pending_clock" ]]; then
    printf 'Upgrade: EASYSHELL_STORAGE_OFFSET=%s -> %s/.env\n' "$pending_clock" "$compose_dir"
  fi
}
# Ensure Compose actually uses the requested image overrides, including the one-shot initializer.
dc config --format json 2>/dev/null | python3 -c '
import json,os,sys
s=json.load(sys.stdin)["services"]
for service,env in (("easyshell-server","EASYSHELL_SERVER_IMAGE"),("easyshell-secrets","EASYSHELL_SERVER_IMAGE"),("easyshell-web","EASYSHELL_WEB_IMAGE"),("easyshell-code-sandbox","EASYSHELL_CODE_SANDBOX_IMAGE")):
 assert s[service]["image"]==os.environ[env]
' 2>/dev/null || die 'Compose does not honor all required target images'
verify_clock
if ((dry_run)); then
  printf 'DRY RUN: would pull fixed application images, stop writers, back up, start with --no-build, and verify health. No image availability or migration proven.\n'
  exit 0
fi
((maintenance)) || die '--maintenance-confirmed required; fence external writers and review active/UNKNOWN work first'
wait_healthy() {
  local service=$1 id deadline=$((SECONDS + timeout))
  while :; do
    id=$(cid "$service")
    [[ -n "$id" && $(health "$id") == 'running healthy' ]] && return 0
    ((SECONDS < deadline)) || die "$service health timeout (candidate never became healthy)"
    sleep 2
  done
}
# Explicit service list avoids changing the MySQL/Redis engine images.
quiet dc pull easyshell-secrets easyshell-server easyshell-web easyshell-code-sandbox || die 'fixed image pull failed (Sandbox must be published); services not stopped'
if [[ -n "$pending_clock" ]]; then
  python3 -I "$clock_tool" save "$compose_dir" "$pending_clock"
  saved=$(unset EASYSHELL_STORAGE_OFFSET; clock_settings) || die 'cannot read back the saved storage clock'
  [[ "${saved%%$'\n'*}" == "\"$pending_clock\"" && "$(clock_settings)" == "$saved" ]] \
    || die 'Compose did not retain the saved EASYSHELL_STORAGE_OFFSET'
fi
stop_writers
make_backup
# --no-deps/--no-recreate preserves existing database identity and engine image.
quiet dc up -d --no-deps --no-recreate --no-build --pull never easyshell-mysql easyshell-redis || die 'existing infrastructure start failed'
quiet dc up -d --no-deps --no-build --pull never easyshell-secrets || die 'secret initializer start failed'
initializer=$(cid easyshell-secrets)
[[ -n "$initializer" ]] || die 'missing secret initializer'
deadline=$((SECONDS + timeout))
while [[ $(inspect '{{.State.Status}}' "$initializer") != exited ]]; do
  ((SECONDS < deadline)) || die 'secret initializer timeout'
  sleep 2
done
[[ $(inspect '{{.State.ExitCode}}' "$initializer") == 0 ]] || die 'secret initializer failed'
# Start the Sandbox before the server. Its startup policy probes run short-lived
# JVMs; on a small host they fail under the CPU load of a simultaneous server boot.
quiet dc up -d --no-deps --no-build --pull never easyshell-code-sandbox || die 'Sandbox candidate start failed'
wait_healthy easyshell-code-sandbox
quiet dc up -d --no-deps --no-build --pull never easyshell-server || die 'candidate start failed'
wait_healthy easyshell-server
[[ $(health "$(cid easyshell-mysql)") == 'running healthy' && $(health "$(cid easyshell-redis)") == 'running healthy' ]] \
  || die 'infrastructure health lost during candidate start'
quiet dc up -d --no-deps --no-build --pull never easyshell-web || die 'web start failed'
web=$(cid easyshell-web)
[[ -n "$web" && $(inspect '{{.State.Running}}' "$web") == true ]] || die 'web not running'
printf 'Candidate healthy; web running. Verify login, retained data/decryption, Agent bindings and UI before reopening ingress. Backup: %s\n' "$backup_dir"
