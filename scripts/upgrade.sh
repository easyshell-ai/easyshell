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
# An older installer runs this bundle's updater against the installed Compose files.
# Forward only missing settings; never replace a site's explicit service overrides.
clock_settings() {
  dc config --format json 2>/dev/null | python3 -c '
import json,re,sys
env=json.load(sys.stdin)["services"]["easyshell-server"].get("environment", {})
offset=env.get("EASYSHELL_STORAGE_OFFSET")
if offset is None:
    print("unset")
elif re.fullmatch(r"([+-](0[0-9]|1[0-3]):[0-5][0-9]|\+14:00)", offset) and offset != "-00:00":
    print(offset)
else:
    sys.exit(1)
print("EASYSHELL_MAINTENANCE_ZONE" in env)
' 2>/dev/null
}
clock_query() {
  docker exec "$mysql" sh -ec '
    export MYSQL_PWD="$(cat /secrets/db_password)"
    exec mysql -uroot --database "$1" -Nse "$2"
  ' sh "$db" "$1" 2>/dev/null
}
verify_clock() {
  local settings offset persisted exists bound
  settings=$(clock_settings) || die 'cannot resolve EASYSHELL_STORAGE_OFFSET; use a MySQL offset from -13:59 to +14:00 (+00:00 for UTC)'
  if [[ ${settings%%$'\n'*} == unset || ${settings##*$'\n'} == False ]]; then
    clock_override=$'services:\n  easyshell-server:\n    environment:'
    if [[ ${settings%%$'\n'*} == unset ]]; then
      clock_override+=$'\n      EASYSHELL_STORAGE_OFFSET:'
    fi
    if [[ ${settings##*$'\n'} == False ]]; then
      clock_override+=$'\n      EASYSHELL_MAINTENANCE_ZONE: ${EASYSHELL_MAINTENANCE_ZONE:-UTC}'
    fi
    settings=$(clock_settings) || die 'cannot forward EASYSHELL_STORAGE_OFFSET; use a MySQL offset from -13:59 to +14:00 (+00:00 for UTC)'
  fi
  offset=${settings%%$'\n'*}
  persisted=$(unset EASYSHELL_STORAGE_OFFSET; clock_settings) || die 'cannot verify persistent EASYSHELL_STORAGE_OFFSET'
  [[ "$offset" == "${persisted%%$'\n'*}" ]] || die 'persist EASYSHELL_STORAGE_OFFSET in the installation .env before upgrading; shell-only overrides cannot survive recreation'
  exists=$(clock_query "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='storage_clock'") || die 'cannot inspect storage clock'
  case "$exists" in
    0) [[ "$offset" != unset ]] || die 'review the historical DATETIME/TIMESTAMP encoding and set EASYSHELL_STORAGE_OFFSET in the installation .env before upgrading (e.g. +08:00 for verified stock 2.0.7)' ;;
    1)
      bound=$(clock_query 'SELECT storage_offset FROM storage_clock WHERE id=1') || die 'cannot read storage clock'
      [[ "$offset" != unset ]] || offset=+00:00
      [[ "$bound" == "$offset" ]] || die 'EASYSHELL_STORAGE_OFFSET does not match the stored database clock' ;;
    *) die 'invalid storage clock census' ;;
  esac
}
verify_clock
# Ensure Compose actually uses the requested image overrides, including the one-shot initializer.
dc config --format json 2>/dev/null | python3 -c '
import json,os,sys
s=json.load(sys.stdin)["services"]
for service,env in (("easyshell-server","EASYSHELL_SERVER_IMAGE"),("easyshell-secrets","EASYSHELL_SERVER_IMAGE"),("easyshell-web","EASYSHELL_WEB_IMAGE"),("easyshell-code-sandbox","EASYSHELL_CODE_SANDBOX_IMAGE")):
 assert s[service]["image"]==os.environ[env]
' 2>/dev/null || die 'Compose does not honor all required target images'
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
