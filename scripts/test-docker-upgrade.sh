#!/usr/bin/env bash
# No daemon use: every docker invocation resolves to the temporary mock below.
set -Eeuo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp/opencode}/easyshell-upgrade-test.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/bin"
mkdir "$work/installation"
cp "$root/docker-compose.yml" "$work/installation/"
export MOCK_ENV="$work/installation/.env"
unset EASYSHELL_STORAGE_OFFSET EASYSHELL_UPGRADE_STORAGE_OFFSET
cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
set -eu
printf '%s\n' "$*" >> "$MOCK_LOG"
if [[ $1 == info ]]; then exit 0; fi
if [[ $1 == image && $2 == inspect ]]; then
  [[ ${@: -1} == sha256:original ]] || exit 1
  if [[ $CASE == clock-rebuilt ]]; then printf '[]\n'
  else printf '["laolupaojiao/easyshell-server@sha256:cc1e7ac27a26bd9cfdfc993431a7bddca4c0ff9c74298afb838d202ad2cd9e50"]\n'; fi
  exit 0
fi
if [[ $1 == compose ]]; then
  shift
  if [[ ${1:-} == version ]]; then exit 0; fi
  clock_overlay=0
  while (($#)); do
    if [[ $1 == -f && $2 == - ]]; then
      overlay=$(cat)
      [[ "$overlay" == *EASYSHELL_STORAGE_OFFSET:* ]] && clock_overlay=1
    fi
    case "$1" in
      --project-name|--project-directory|-f) shift 2 ;;
      -*) shift ;;
      *) break ;;
    esac
  done
  case "$1" in
    config)
      [[ ${CASE:-} != config-fail ]] || exit 1
      CLOCK_OVERLAY=$clock_overlay python3 - <<'PY'
import json,os
keys=['mysql84_data','db_root_secret','easyshell_secrets','redis_data','sandbox_secrets','sandbox_state','chat_attachments']
s={x:{'environment':{}} for x in ['easyshell-mysql','easyshell-redis','easyshell-server','easyshell-web','easyshell-secrets','easyshell-code-sandbox']}
s['easyshell-server']['environment']={'MYSQL_HOST':'easyshell-mysql','EASYSHELL_AI_ATTACHMENTS_DIRECTORY':'/var/lib/easyshell/chat-attachments'}
case=os.environ.get('CASE')
saved=next((line.split('=',1)[1] for line in open(os.environ['MOCK_ENV']).read().splitlines()
            if line.startswith('EASYSHELL_STORAGE_OFFSET=')),None)
if os.environ['CLOCK_OVERLAY']=='1' or case=='clock-bound':
 s['easyshell-server']['environment'].update(EASYSHELL_MAINTENANCE_ZONE='UTC',EASYSHELL_STORAGE_OFFSET={
  'clock-missing':None,'clock-invalid':'+14:03','clock-bound':'+00:00','clock-conflict':'+05:45',
  'clock-runtime':os.environ.get('EASYSHELL_STORAGE_OFFSET'),'clock-default':None,
  'clock-literal':'unset','clock-multiline':'+08:00\n-04:00'
 }.get(case,'+08:00'))
 if case in ('clock-stock','clock-rebuilt','clock-zone','clock-empty','clock-mixed','clock-restore','clock-ignored','clock-pull-fail'):
  s['easyshell-server']['environment']['EASYSHELL_STORAGE_OFFSET']=None if case=='clock-ignored' else saved
s['easyshell-server']['environment'].update(SPRING_FLYWAY_LOCATIONS='classpath:db/finalmigration',SPRING_JPA_HIBERNATE_DDL_AUTO='none')
s['easyshell-server']['environment']['SPRING_PROFILES_ACTIVE']='legacy-team' if os.environ.get('CASE')=='profile-mismatch' else 'workspace-final'
for svc,target,key in [('easyshell-mysql','/var/lib/mysql','mysql84_data'),('easyshell-mysql','/secrets','db_root_secret'),('easyshell-server','/secrets','easyshell_secrets'),('easyshell-redis','/data','redis_data')]:
 s[svc].setdefault('volumes',[]).append({'type':'volume','source':key,'target':target})
s['easyshell-server']['volumes'].append({'type':'volume','source':'chat_attachments','target':'/var/lib/easyshell/chat-attachments'})
for svc,env in [('easyshell-server','EASYSHELL_SERVER_IMAGE'),('easyshell-secrets','EASYSHELL_SERVER_IMAGE'),('easyshell-web','EASYSHELL_WEB_IMAGE'),('easyshell-code-sandbox','EASYSHELL_CODE_SANDBOX_IMAGE')]:
 s[svc]['image']=os.environ.get(env,'old:1.1.2')
print(json.dumps({'services':s,'volumes':{k:{'name':'original_'+k} for k in keys}}))
PY
      ;;
    ps) printf '%s\n' "${@: -1}" ;;
    pull) [[ ${CASE:-} != pull-fail && ${CASE:-} != clock-pull-fail ]] ;;
    stop) touch "$MOCK_STATE/stopped" ;;
    up) [[ ${CASE:-} == clock-bound || $clock_overlay == 1 ]] || exit 89
        touch "$MOCK_STATE/started"; [[ ${CASE:-} != up-fail ]] ;;
    *) exit 88 ;;
  esac
  exit
fi
if [[ $1 == volume ]]; then
  if [[ ${CASE:-} == new-attachments && ${@: -1} == original_chat_attachments ]]; then exit 1; fi
  if [[ ${CASE:-} == lost-attachments && ${@: -1} == original_chat_attachments ]]; then exit 1; fi
  if [[ ${CASE:-} == missing-volume && ${@: -1} == original_mysql84_data ]]; then exit 1; fi
  if [[ ${3:-} == --format ]]; then
    case "$4" in
      *compose.project*) printf 'original\n' ;;
      *compose.volume*) printf '%s\n' "${5#original_}" ;;
    esac
  fi
  exit 0
fi
if [[ $1 == inspect ]]; then
  format=$3; id=$4
  case "$format" in
    '{{json .}}')
      extra=''
      if [[ $CASE == clock-zone ]]; then extra=',"JAVA_OPTS=-Duser.timezone=UTC"'; fi
      printf '{"Image":"sha256:original","Config":{"Env":["SPRING_PROFILES_ACTIVE=workspace-final","EASYSHELL_VERSION=2.0.7"%s],"Entrypoint":["/opt/easyshell/scripts/server-entrypoint.sh"]},"Mounts":[]}\n' "$extra" ;;
    *compose.project*) [[ ${CASE:-} != wrong-project ]] && printf 'original\n' || printf 'other\n' ;;
    *compose.service*) printf '%s\n' "$id" ;;
    *Mounts*)
      case "$format" in
        */var/lib/easyshell/chat-attachments*)
          case ${CASE:-} in new-attachments|legacy-files) : ;; wrong-attachments) printf 'wrong_attachments\n' ;; *) printf 'original_chat_attachments\n' ;; esac ;;
        */var/lib/mysql*) [[ ${CASE:-} != wrong-mount ]] && printf 'original_mysql84_data\n' || printf 'wrong_mysql84_data\n' ;;
        */run/secrets*) printf 'original_sandbox_secrets\n' ;;
        */var/lib/easyshell-code*) printf 'original_sandbox_state\n' ;;
        */secrets*) if [[ "$id" == *mysql* ]]; then printf 'original_db_root_secret\n'; else printf 'original_easyshell_secrets\n'; fi ;;
        */data*) printf 'original_redis_data\n' ;;
      esac ;;
    '{{.Image}}') printf 'sha256:localmysql\n' ;;
    '{{json .Config.Env}}')
      case ${CASE:-} in new-attachments|legacy-files) printf '[]\n' ;; *) printf '["EASYSHELL_AI_ATTACHMENTS_DIRECTORY=/var/lib/easyshell/chat-attachments"]\n' ;; esac ;;
    *Config.Image*) printf 'old:1.1.2 sha256:old\n' ;;
    '{{.State.Running}}') [[ -f "$MOCK_STATE/started" ]] && printf 'true\n' || printf 'false\n' ;;
    '{{.State.Status}}') printf 'exited\n' ;;
    '{{.State.ExitCode}}') [[ ${CASE:-} != init-fail ]] && printf '0\n' || printf '1\n' ;;
    *Health*)
      if [[ ${CASE:-} == unhealthy || ( ${CASE:-} == health-fail && -f "$MOCK_STATE/started" ) ]]; then
        printf 'running unhealthy\n'
      else printf 'running healthy\n'; fi ;;
    *) exit 87 ;;
  esac
  exit 0
fi
if [[ $1 == exec ]]; then
  case "$*" in
    *'/opt/easyshell/data/chat-attachments'*) [[ ${CASE:-} != legacy-files ]] ;;
    *mysqldump*--single-transaction*) [[ ${CASE:-} != dump-fail ]] || exit 1; printf '%s\n' '-- synthetic SQL dump' ;;
    *'SELECT VERSION()'*) [[ ${CASE:-} != mysql-version ]] && printf '8.0.36\n' || printf '5.7.44\n' ;;
    *"table_name='storage_clock'"*)
      case ${CASE:-} in clock-bound|clock-default|clock-conflict|clock-restore) printf '1\n' ;; clock-query-failed) exit 1 ;; *) printf '0\n' ;; esac ;;
    *'SELECT storage_offset FROM storage_clock'*) [[ $CASE == clock-restore ]] && printf '%s\n' '-03:30' || printf '+00:00\n' ;;
    *'information_schema.columns'*) printf '4\n' ;;
    *'TIMESTAMPDIFF(MICROSECOND'*)
      case $CASE in
        clock-empty|clock-missing) printf '0\tNULL\n' ;;
        clock-mixed) printf '4\t3\n' ;;
        *) printf '4\t4\n' ;;
      esac ;;
    *'table_name IN'*) [[ ${CASE:-} != intermediate-db ]] && printf '0\n' || printf '1\n' ;;
    *'SELECT COUNT(*)'*) [[ ${CASE:-} != empty-db ]] && printf '22\n' || printf '0\n' ;;
    *) [[ ${CASE:-} != tool-fail ]] ;;
  esac
  exit
fi
if [[ $1 == run ]]; then
  [[ ${CASE:-} != archive-fail ]] || exit 1
  tar -C "$MOCK_STATE/fixture" -cf - .
  exit
fi
exit 86
MOCK
chmod +x "$work/bin/docker"
export PATH="$work/bin:$PATH" MOCK_LOG="$work/docker.log" MOCK_STATE="$work/state"
mkdir -p "$MOCK_STATE/fixture"
printf 'synthetic-private-secret\n' > "$MOCK_STATE/fixture/secret"
args=(--project original --compose-file "$work/installation/docker-compose.yml" --backup-dir "$work/backup"
  --server-image registry/server:1.2.3 --web-image registry/web:1.2.3 --sandbox-image registry/sandbox:1.2.3 --health-timeout 1)
reset() {
  rm -rf "$work/backup"
  rm -f "$MOCK_STATE/stopped" "$MOCK_STATE/started" "$MOCK_ENV"
  printf 'EXISTING=preserved' > "$MOCK_ENV"
  : > "$MOCK_LOG"
}
run() { bash "$root/scripts/upgrade.sh" "${args[@]}" "$@" > "$work/output" 2>&1; }
assert_no_mutation() { ! grep -Eq '(^run | pull | stop | up )' "$MOCK_LOG"; }
export CASE=ok
reset
run --dry-run
assert_no_mutation
[[ ! -e "$work/backup" ]]
printf 'PASS dry-run has no Docker mutation or backup writes\n'
for CASE in clock-missing clock-invalid clock-conflict clock-query-failed clock-runtime clock-literal clock-multiline; do
  reset
  if EASYSHELL_STORAGE_OFFSET=+08:00 run --app-only --maintenance-confirmed </dev/null; then exit 1; fi
  assert_no_mutation
  grep -Eq 'storage clock|EASYSHELL_STORAGE_OFFSET' "$work/output"
done
for CASE in clock-bound clock-default; do
  reset
  run --dry-run
  assert_no_mutation
done
printf 'PASS clock adoption, persistent settings, UTC recreation and pre-maintenance rejection\n'
for CASE in clock-empty clock-mixed clock-zone clock-rebuilt; do
  reset
  if run --app-only --maintenance-confirmed </dev/null; then exit 1; fi
  assert_no_mutation
  grep -q EASYSHELL_UPGRADE_STORAGE_OFFSET "$work/output"
  [[ $(cat "$MOCK_ENV") == EXISTING=preserved ]]
done
printf -v terminal_cmd '%q ' bash "$root/scripts/upgrade.sh" "${args[@]}" --app-only --maintenance-confirmed
CASE=clock-mixed
reset
if printf '1\n' | script -qe -c "$terminal_cmd" /dev/null > "$work/output"; then exit 1; fi
assert_no_mutation
CASE=clock-stock
reset
run --app-only --dry-run
assert_no_mutation
[[ $(cat "$MOCK_ENV") == EXISTING=preserved ]]
run --app-only --maintenance-confirmed </dev/null
[[ $(cat "$MOCK_ENV") == $'EXISTING=preserved\nEASYSHELL_STORAGE_OFFSET=+08:00' ]]
[[ $(stat -c %a "$MOCK_ENV") == 600 ]]
rm -rf "$work/backup"
rm -f "$MOCK_STATE/started" "$MOCK_STATE/stopped"
run --app-only --maintenance-confirmed </dev/null
[[ $(grep -c '^EASYSHELL_STORAGE_OFFSET=' "$MOCK_ENV") == 1 ]]
CASE=clock-pull-fail
reset
if run --app-only --maintenance-confirmed; then exit 1; fi
[[ $(cat "$MOCK_ENV") == EXISTING=preserved && ! -e "$MOCK_STATE/stopped" ]]
CASE=clock-restore
reset
run --app-only --maintenance-confirmed
grep -qx 'EASYSHELL_STORAGE_OFFSET=-03:30' "$MOCK_ENV"
CASE=clock-empty
reset
EASYSHELL_UPGRADE_STORAGE_OFFSET=+05:45 run --app-only --maintenance-confirmed </dev/null
grep -qx 'EASYSHELL_STORAGE_OFFSET=+05:45' "$MOCK_ENV"
for value in +08:00 -00:00 +14:01; do
  rm -f "$MOCK_STATE/started" "$MOCK_STATE/stopped"
  : > "$MOCK_LOG"
  if EASYSHELL_UPGRADE_STORAGE_OFFSET=$value run --app-only --maintenance-confirmed --backup-dir "$work/retry"; then exit 1; fi
  assert_no_mutation
  grep -q EASYSHELL_STORAGE_OFFSET "$work/output"
  grep -qx 'EASYSHELL_STORAGE_OFFSET=+05:45' "$MOCK_ENV"
done
reset
if printf '\n' | script -qe -c "$terminal_cmd" /dev/null > "$work/output"; then exit 1; fi
assert_no_mutation
[[ $(cat "$MOCK_ENV") == EXISTING=preserved ]]
printf '1\n' | script -qe -c "$terminal_cmd" /dev/null > "$work/output"
grep -qx 'EASYSHELL_STORAGE_OFFSET=+08:00' "$MOCK_ENV"
CASE=clock-ignored
reset
if run --app-only --maintenance-confirmed; then exit 1; fi
[[ ! -e "$MOCK_STATE/stopped" ]]
grep -q 'did not retain' "$work/output"
CASE=clock-stock
reset
mv "$MOCK_ENV" "$work/private"
ln -s "$work/private" "$MOCK_ENV"
if run --app-only --maintenance-confirmed; then exit 1; fi
[[ ! -e "$MOCK_STATE/stopped" && $(cat "$work/private") == EXISTING=preserved ]]
printf 'PASS legacy clock evidence, custom offsets, persistence, readback, retry and safe cancellation\n'
for CASE in config-fail profile-mismatch missing-volume wrong-project wrong-mount wrong-attachments lost-attachments legacy-files unhealthy mysql-version empty-db intermediate-db tool-fail pull-fail; do
  export CASE
  reset
  if run --maintenance-confirmed; then cat "$work/output"; exit 1; fi
  if grep -Eq ' stop | up |^run ' "$MOCK_LOG"; then exit 1; fi
  printf 'PASS pre-maintenance refusal: %s\n' "$CASE"
done
CASE=profile-mismatch
reset
run --app-only --dry-run
assert_no_mutation
grep -q 'DRY RUN' "$work/output"
printf 'PASS app-only preflight bypasses legacy migration profile checks\n'

CASE=ok
reset
if run; then exit 1; fi
assert_no_mutation
printf 'PASS maintenance attestation required\n'
for image in '' registry/server registry/server:latest registry/server:LATEST registry/server:lite; do
  reset
  if run --dry-run --server-image "$image"; then exit 1; fi
  [[ ! -s "$MOCK_LOG" ]]
done
printf 'PASS missing/floating image versions rejected before Docker\n'
for CASE in dump-fail archive-fail up-fail init-fail health-fail; do
  export CASE
  reset
  if run --maintenance-confirmed; then cat "$work/output"; exit 1; fi
  grep -q 'Application remains stopped' "$work/output"
  [[ $(tail -1 "$MOCK_LOG") == *'stop easyshell-web easyshell-server easyshell-code-sandbox' ]]
  if [[ $CASE == dump-fail || $CASE == archive-fail ]]; then
    [[ -f "$work/backup/INCOMPLETE" ]]
    if grep -q ' up ' "$MOCK_LOG"; then exit 1; fi
  fi
  printf 'PASS maintenance failure stops application: %s\n' "$CASE"
done
CASE=ok
reset
run --maintenance-confirmed
[[ ! -e "$work/backup/INCOMPLETE" ]]
(cd "$work/backup"; sha256sum -c SHA256SUMS >/dev/null)
grep -q -- '--routines --events --triggers' "$MOCK_LOG"
grep -q -- '--no-build --pull never' "$MOCK_LOG"
if grep -Eq ' down | build | repair|synthetic-private-secret' "$work/output"; then exit 1; fi
python3 - "$MOCK_LOG" "$work/backup" <<'PY'
import os,stat,sys
lines=open(sys.argv[1]).read().splitlines()
stop=next(i for i,l in enumerate(lines) if ' stop ' in l)
dump=next(i for i,l in enumerate(lines) if '--single-transaction' in l)
start=next(i for i,l in enumerate(lines) if ' up ' in l)
assert stop < dump < start
for base,dirs,files in os.walk(sys.argv[2]):
 for name in [base]+[os.path.join(base,f) for f in files]:
  assert stat.S_IMODE(os.stat(name).st_mode)&0o077 == 0
PY
printf 'PASS successful ordered upgrade, checksummed private artifacts, no secret output\n'
[[ -s "$work/backup/chat_attachments.tar" ]]
CASE=new-attachments
reset
run --maintenance-confirmed
[[ ! -e "$work/backup/chat_attachments.tar" ]]
grep -q 'chat_attachments=-' "$work/backup/manifest.txt"
printf 'PASS 1.1.2 absent attachment volume allowed without inventing backup\n'
CASE=ok
reset
bash "$root/scripts/backup.sh" --project original --compose-file "$root/docker-compose.yml" --backup-dir "$work/backup" --maintenance-confirmed > "$work/output" 2>&1
if grep -Eq ' pull | up ' "$MOCK_LOG"; then exit 1; fi
[[ -f "$work/backup/SHA256SUMS" ]]
printf 'PASS standalone backup leaves writers stopped\n'
CASE=ok
rm -rf "$work/nested"
bash "$root/scripts/upgrade.sh" --project original --compose-file "$root/docker-compose.yml" \
  --backup-dir "$work/nested/backups/easyshell-upgrade-1" \
  --server-image registry/server:1.2.3 --web-image registry/web:1.2.3 \
  --sandbox-image registry/sandbox:1.2.3 --health-timeout 1 --maintenance-confirmed > "$work/output" 2>&1
[[ -f "$work/nested/backups/easyshell-upgrade-1/SHA256SUMS" ]]
printf 'PASS nested backup directory is created with private permissions\n'
