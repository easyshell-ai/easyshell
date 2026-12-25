#!/usr/bin/env bash
# Isolated Compose, daemon, state and command targets; no live Docker or sudo.
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-uninstall-test.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

work=$(realpath "$work")
mkdir -p "$work/bin" "$work/home" "$work/other"
export HOME="$work/home" XDG_STATE_HOME="$work/home/state" LANG=C PATH="$work/bin:/usr/bin:/bin"
export TMPDIR="$work"
unset EASHELL_UNINSTALL_COMMAND EASHELL_UNINSTALL_DIR
export MOCK_LOG="$work/docker.log" MOCK_ROOT="$work/instance" FAULT='' ENGINE="$work/engine"
export CID NID OTHER
printf -v CID '%064d' 1
printf -v NID '%064d' 2
printf -v OTHER '%064d' 3
printf 'COMPOSE_PROJECT_NAME=inactive\nEASHELL_VERSION=2.0.2\n' > "$work/other/.env"
printf 'image: laolupaojiao/easyshell-server:2.0.2\n' > "$work/other/docker-compose.yml"
cp "$root/scripts/easyshell-cli.sh" "$work/other/easyshell"

cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
set -eu
printf '%s\n' "$*" >> "$MOCK_LOG"
project='label=com.docker.compose.project=example'
owner="$MOCK_ROOT"
service=easyshell-server
volume=mysql84_data
created=2026-01-01T00:00:00Z
label=''
files="$owner/docker-compose.yml"
if [[ -f $ENGINE/owner ]]; then
  label=",\"ai.easyshell.instance\":\"$(cat "$ENGINE/owner")\""
  files+=",$owner/.easyshell-instance.json"
fi
if [[ -f $ENGINE/override ]]; then files+=",$(cat "$ENGINE/override")"; fi
case "$FAULT" in
  other-root) owner="$MOCK_ROOT/../other" ;;
  orphan) service=other ;;
  undeclared) volume=other ;;
  replaced) created=2026-02-01T00:00:00Z ;;
  forged) files+=",/tmp/easyshell-images.unverified.yml" ;;
  nonce) label=',"ai.easyshell.instance":"other"' ;;
esac
case "$*" in
  'info --format {{.ID}}')
    if [[ $FAULT == after-cli && -x $HOME/../bin/easyshell ]]; then exit 46; fi
    echo fake-engine ;;
  'volume ls -q')
    [[ $FAULT != names ]] || exit 29
    if [[ -f $ENGINE/volume || $FAULT == unlabelled ]]; then echo example_mysql84_data; fi ;;
  'network ls --no-trunc --format {{.Name}} {{.ID}}')
    if [[ -f $ENGINE/network ]]; then echo "example_default $NID"; fi ;;
  'ps -a --no-trunc --format {{.Names}} {{.ID}}')
    if [[ -f $ENGINE/container ]]; then echo "easyshell-server $CID"; fi ;;
  'compose '*"-f $MOCK_ROOT/.easyshell-instance.json config --quiet"|'compose '*"-f $MOCK_ROOT/.easyshell-instance.json pull") ;;
  'compose '*"-f $MOCK_ROOT/.easyshell-instance.json up "*)
    [[ -s $MOCK_ROOT/.easyshell-ownership.json ]] || exit 42
    python3 -I - "$MOCK_ROOT/.easyshell-instance.json" <<'PY' > "$ENGINE/owner"
import json, sys
with open(sys.argv[1]) as source:
    config = json.load(source)
owners = {entry['labels']['ai.easyshell.instance'] for section in config.values() for entry in section.values()}
token, = owners
print(token)
PY
    touch "$ENGINE/volume" "$ENGINE/network"
    [[ $FAULT != interrupt ]] || exit 43
    touch "$ENGINE/container" ;;
  "compose --project-name example --project-directory $MOCK_ROOT -f $MOCK_ROOT/docker-compose.yml config --format json")
    [[ $FAULT != config ]] || exit 17
    printf '%s\n' '{"name":"example","services":{"easyshell-server":{"container_name":"easyshell-server","image":"laolupaojiao/easyshell-server:2.0.2","volumes":[{"type":"volume","source":"mysql84_data","target":"/data"}],"networks":{"default":null}}},"volumes":{"mysql84_data":{"name":"example_mysql84_data"}},"networks":{"default":{"name":"example_default"}}}' ;;
  "ps -aq --no-trunc --filter $project")
    [[ $FAULT != query ]] || exit 18
    if [[ -f $ENGINE/container ]]; then echo "$CID"; fi ;;
  "container inspect $CID")
    [[ $FAULT != inspect ]] || exit 19
    image=laolupaojiao/easyshell-server:2.0.8
    if [[ $FAULT == old-image ]]; then image=laolupaojiao/easyshell-server:2.0.7; fi
    if [[ $FAULT == changed && -e $ENGINE/stopped ]]; then owner=other; fi
    cat <<JSON
[{"Id":"$CID","Name":"/$service","Config":{"Image":"$image","Labels":{"com.docker.compose.service":"$service","com.docker.compose.project":"example","com.docker.compose.project.working_dir":"$owner","com.docker.compose.project.config_files":"$files","com.docker.compose.oneoff":"False"$label}},"Mounts":[{"Type":"volume","Name":"example_mysql84_data","Destination":"/data"}],"NetworkSettings":{"Networks":{"example_default":{"NetworkID":"$NID"}}}}]
JSON
    ;;
  "network ls -q --no-trunc --filter $project")
    if [[ -f $ENGINE/network ]]; then echo "$NID"; fi ;;
  "network inspect $NID")
    echo "[{\"Id\":\"$NID\",\"Name\":\"example_default\",\"Labels\":{\"com.docker.compose.network\":\"default\",\"com.docker.compose.project\":\"example\"$label},\"Containers\":{}}]" ;;
  "volume ls -q --filter $project")
    if [[ -f $ENGINE/volume ]]; then echo example_mysql84_data; fi ;;
  'volume inspect example_mysql84_data')
    [[ -e $ENGINE/volume ]] || exit 1
    echo "[{\"Name\":\"example_mysql84_data\",\"Driver\":\"local\",\"CreatedAt\":\"$created\",\"Labels\":{\"com.docker.compose.volume\":\"$volume\",\"com.docker.compose.project\":\"example\"$label}}]" ;;
  'volume inspect example_easyshell_secrets'|'volume inspect example_db_root_secret') [[ -f $ENGINE/volume ]] ;;
  "ps -aq --no-trunc --filter network=$NID"|'ps -aq --no-trunc --filter volume=example_mysql84_data')
    [[ $FAULT != references ]] || exit 20
    if [[ -f $ENGINE/container ]]; then echo "$CID"; fi
    if [[ $FAULT == shared ]]; then echo "$OTHER"; fi ;;
  "stop $CID") touch "$ENGINE/stopped" ;;
  "rm $CID") rm -- "$ENGINE/container" ;;
  "network rm $NID")
    [[ $FAULT != network-rm ]] || exit 21
    rm -- "$ENGINE/network" ;;
  'volume rm example_mysql84_data')
    [[ $FAULT != volume-rm ]] || exit 22
    if [[ $FAULT != silent ]]; then rm -- "$ENGINE/volume"; fi ;;
  'image inspect '*) cat "$ENGINE/tags" ;;
  *) exit 99 ;;
esac
MOCK
cat > "$work/bin/sudo" <<'MOCK'
#!/usr/bin/env bash
set -eu
[[ "$3" == "$ENGINE/system-state" ]] || exit 90
case "$1" in
  cat) cat -- "$3" ;;
  rm)
    rm -- "$3"
    # A new unrelated file appears after the last preflight but before rmdir.
    touch "$MOCK_ROOT/late-file" ;;
  *) exit 91 ;;
esac
MOCK
chmod +x "$work/bin/docker" "$work/bin/sudo"

# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"
ROOT=$MOCK_ROOT
SYSTEM_STATE_FILE="$ENGINE/system-state"
EASHELL_CLI_TARGET="$work/bin/easyshell"
SUDO=''
ASSUME_YES=1
PRODUCT_VERSION=2.0.2

check_resources() { :; }
check_ports() { :; }
print_ready() { :; }
start_fresh_stack() { compose up -d --force-recreate easyshell-server || exit 43; }

fixture() {
  FAULT='' DRY_RUN=0 KEEP_DATA=0
  rm -rf -- "$MOCK_ROOT" "$ENGINE" "$STATE_DIR" "$work/bin/easyshell"
  mkdir -p "$ROOT/scripts" "$ENGINE"
  if [[ ${1:-} == system ]]; then printf '%s\n' "$ROOT" > "$SYSTEM_STATE_FILE"; fi
  cp "$root"/scripts/*.sh "$root/scripts/upgrade_clock.py" "$ROOT/scripts/"
  cp "$root/install.sh" "$ROOT/"
  printf 'COMPOSE_PROJECT_NAME=example\nEASHELL_VERSION=2.0.2\n' > "$ROOT/.env"
  cp "$root/docker-compose.yml" "$ROOT/"
  touch "$ENGINE/unrelated"
  printf '[{"Id":"sha256:%s","RepoTags":["laolupaojiao/easyshell-server:2.0.2","other:stable"]}]\n' "$OTHER" > "$ENGINE/tags"
  : > "$MOCK_LOG"
  if [[ ${1:-} == empty ]]; then return; fi
  prepare_install
  start_fresh_stack
  record_instance
  [[ -f "$ROOT/.easyshell-ownership.json" ]] || fail 'ownership not recorded'
  : > "$MOCK_LOG"
}

attempt() {
  local rc=0
  handle_uninstall > "$work/result" 2>&1 || rc=$?
  if [[ $1 == success ]]; then
    if ((rc)); then cat "$work/result" "$MOCK_LOG"; fail "$FAULT unexpected failure"; fi
  else
    ((rc != 0)) || fail "$FAULT unexpected success"
    grep -q 'Uninstall incomplete' "$work/result" || fail "$FAULT missing partial result"
    if grep -Eq 'fully uninstalled|installation directory removed|Verified containers and networks removed' "$work/result"; then fail "$FAULT false success"; fi
  fi
  if grep -Eq '^image|^rmi| down|--remove-orphans|(^| )rm -f' "$MOCK_LOG"; then fail 'unsafe deletion scope'; fi
  [[ -e $ENGINE/unrelated && -e $ENGINE/tags && -f $work/other/.env ]] || fail 'foreign object removed'
  cmp "$root/scripts/easyshell-cli.sh" "$work/other/easyshell" || fail 'other CLI changed'
}

untouched() {
  if grep -Eq '(^| )(stop|rm)( |$)' "$MOCK_LOG"; then fail "$FAULT deletion attempted"; fi
  [[ -e $ENGINE/container && -e $ENGINE/network && -e $ENGINE/volume && -e $MOCK_ROOT/.env ]] || fail 'resources changed'
  [[ -f $EASHELL_CLI_TARGET && -f $STATE_FILE ]] || fail 'CLI or state changed'
}

refuse_install() {
  : > "$MOCK_LOG"
  cp "$ROOT/.env" "$work/before"
  if ( fresh_install ) > "$work/result" 2>&1; then fail "$FAULT accepted unsafe install"; fi
  grep -q 'Cannot verify project ownership' "$work/result" || { cat "$work/result"; fail 'wrong refusal'; }
  if grep -Eq ' (up|pull|build|stop|rm|down)( |$)' "$MOCK_LOG"; then fail 'mutated before refusal'; fi
  cmp "$ROOT/.env" "$work/before" || fail 'changed environment before refusal'
}

fixture empty
for FAULT in query names unlabelled; do refuse_install; done
[[ ! -e $ROOT/.easyshell-ownership.json ]] || fail 'unverified project received proof'
touch "$ENGINE/container" "$ENGINE/network" "$ENGINE/volume"
FAULT=other-root
refuse_install
FAULT=''
refuse_install
instance_resources update "$EASHELL_CLI_TARGET" || fail 'scoped legacy update unavailable'
[[ ! -e $ROOT/.easyshell-ownership.json ]] || fail 'legacy update invented ownership'
fixture
for FAULT in query other-root nonce; do refuse_install; done
printf 'PASS pre-mutation refusal for failed inventory, unlabelled, legacy and foreign projects\n'

fixture
printf '\n' >> "$ROOT/scripts/upgrade_clock.py"
attempt failure
[[ -e $ENGINE/container && -e $ENGINE/volume ]] || fail 'modified upgrade helper allowed removal'
printf 'PASS tracked clock helper cannot be replaced before uninstall\n'

fixture empty
FAULT=interrupt
if ( fresh_install ) > "$work/result" 2>&1; then fail 'interruption ignored'; fi
[[ -s $ROOT/.easyshell-ownership.json && -e $ENGINE/volume && ! -e $ENGINE/container ]] || fail 'missing provisional receipt'
cp "$ENGINE/owner" "$work/nonce"
FAULT=nonce
refuse_install
FAULT=''
( fresh_install ) > "$work/result" 2>&1 || { cat "$work/result"; fail 'resume failed'; }
cmp "$work/nonce" "$ENGINE/owner" || fail 'resume changed the owner'
[[ -e $ENGINE/container && -f $ROOT/.easyshell-installed ]] || fail 'resume did not finish'
attempt success
[[ ! -e $ROOT && ! -e $ENGINE/volume ]] || fail 'resumed installation not removed'
printf 'PASS interrupted creation, rejected impostor, resume and uninstall\n'

fixture empty
prepare_install
start_fresh_stack
FAULT=after-cli
if ( record_instance ) > "$work/result" 2>&1; then fail 'CLI interruption ignored'; fi
FAULT=''
[[ -x $EASHELL_CLI_TARGET ]] || fail 'CLI not published'
attempt failure
mv "$EASHELL_CLI_TARGET" "$work/original"
cp "$work/original" "$EASHELL_CLI_TARGET"
refuse_install
mv -f "$work/original" "$EASHELL_CLI_TARGET"
( choose_action; [[ $ACTION == install ]] && fresh_install ) > "$work/result" 2>&1 || { cat "$work/result"; fail 'CLI resume failed'; }
attempt success
[[ ! -e $ROOT && ! -e $EASHELL_CLI_TARGET ]] || fail 'resumed command not removed'
printf 'PASS interrupted CLI publication, identity check, resume and uninstall\n'

# Exercise the real guarded installer and bundle refresh; only the network and
# the updater subprocess are replaced, including its Compose labels and backup.
download_bundle_to() {
  mkdir -p "$1/out/scripts"
  cp "$root/install.sh" "$root/docker-compose.yml" "$1/out/"
  cp "$root/scripts/easyshell-cli.sh" "$1/out/scripts/"
  cat > "$1/out/scripts/upgrade.sh" <<'UPDATER'
#!/usr/bin/env bash
set -eu
[[ $1 == --compose-file && $2 == "$MOCK_ROOT/docker-compose.yml" ]]
shift 2
if [[ -f $ENGINE/owner ]]; then
  [[ $1 == --compose-file && $2 == "$MOCK_ROOT/.easyshell-instance.json" ]]
  shift 2
fi
[[ $1 == --compose-file && -f $2 && $3 == --project && $4 == example ]]
[[ $5 == --backup-dir && $6 == "$MOCK_ROOT/backups/"* ]]
printf '%s\n' "$2" > "$ENGINE/override"
mkdir -p "$6"
printf 'preserve me\n' > "$6/database.sql"
UPDATER
  chmod +x "$1/out/scripts/upgrade.sh"
}
fixture
cp "$root/scripts/upgrade.sh" "$ROOT/scripts/"
chmod +x "$ROOT/scripts/upgrade.sh"
( MAINTENANCE=1; PRODUCT_VERSION=2.0.8; update_guarded 2.0.2 1 ) > "$work/result" 2>&1 || { cat "$work/result"; fail 'upgrade failed'; }
[[ -s $ENGINE/override && ! -e $(cat "$ENGINE/override") ]] || fail 'temporary image override not removed'
FAULT=forged
attempt failure
untouched
FAULT=''
attempt success
grep -q 'Backups and their parent directory retained' "$work/result" || fail 'backup status missing'
grep -qx 'preserve me' "$ROOT"/backups/*/database.sql || fail 'backup changed'
[[ ! -e $ROOT/install.sh && ! -e $ENGINE/volume && ! -e $STATE_FILE && ! -e $EASHELL_CLI_TARGET ]] || fail 'upgrade cleanup incomplete'
printf 'PASS guarded upgrade, exact generated override provenance and retained backup\n'

fixture empty
touch "$ENGINE/container" "$ENGINE/network" "$ENGINE/volume"
cp "$root/scripts/upgrade.sh" "$ROOT/scripts/"
chmod +x "$ROOT/scripts/upgrade.sh"
printf '#!/bin/sh\nexit 0\n' > "$EASHELL_CLI_TARGET"
cp "$EASHELL_CLI_TARGET" "$work/legacy-cli"
( MAINTENANCE=1; PRODUCT_VERSION=2.0.8; update_guarded 2.0.7 1 ) > "$work/result" 2>&1 || { cat "$work/result"; fail 'legacy upgrade failed'; }
instance_resources lifecycle "$EASHELL_CLI_TARGET" || fail 'legacy override lost after upgrade'
attempt failure
untouched
cmp "$work/legacy-cli" "$EASHELL_CLI_TARGET" || fail 'legacy CLI replaced'
[[ ! -e $ROOT/.easyshell-ownership.json ]] || fail 'legacy upgrade granted deletion permission'
printf 'PASS receiptless legacy update preserves command and cannot grant uninstall rights\n'

# v2.0.7:install.sh update_guarded used mktemp, refreshed the bundle, removed
# the override, pinned .env and installed the new command without a receipt.
fixture empty
touch "$ENGINE/container" "$ENGINE/network" "$ENGINE/volume"
mkdir -p "$STATE_DIR"
printf '%s\n' "$ROOT" > "$STATE_FILE"
printf 'COMPOSE_PROJECT_NAME=example\nEASHELL_VERSION=2.0.7\n' > "$ROOT/.env"
old_override=$(mktemp "$TMPDIR/easyshell-images.XXXXXX.yml")
printf '%s\n' "$old_override" > "$ENGINE/override"
download_bundle_to "$work/shipped"
printf '2.0.8\n' > "$work/shipped/out/VERSION"
refresh_installed_bundle "$work/shipped/out"
PRODUCT_VERSION=2.0.8 pin_env_version
cp "$ROOT/VERSION" "$ROOT/.easyshell-installed"
cp "$ROOT/scripts/easyshell-cli.sh" "$EASHELL_CLI_TARGET"
if instance_resources lifecycle "$EASHELL_CLI_TARGET" 2>/dev/null; then fail 'accepted extant override'; fi
rm -- "$old_override"
for FAULT in old-image forged other-root; do
  if instance_resources lifecycle "$EASHELL_CLI_TARGET" 2>/dev/null; then fail "unsafe legacy handover: $FAULT"; fi
done
FAULT=''
[[ ! -e $ROOT/.easyshell-legacy-update.json ]] || fail 'failed handover persisted'
instance_resources lifecycle "$EASHELL_CLI_TARGET" || fail 'shipped override blocked lifecycle'
attempt failure
( MAINTENANCE=1; PRODUCT_VERSION=2.0.9; update_guarded 2.0.8 1 ) > "$work/result" 2>&1 || { cat "$work/result"; fail 'next guarded update failed'; }
[[ $(cat "$ENGINE/override") != "$old_override" && ! -e $ROOT/.easyshell-ownership.json ]] || fail 'bad handover'
instance_resources lifecycle "$EASHELL_CLI_TARGET" || fail 'next override lost'
attempt failure
untouched
printf 'PASS shipped v2.0.7 override handover and subsequent guarded upgrade without deletion rights\n'

fixture
DRY_RUN=1
attempt success
untouched
grep -q 'dry-run: verified volumes:' "$work/result"
DRY_RUN=0
attempt success
[[ ! -e $ROOT && ! -e $EASHELL_CLI_TARGET && ! -e $STATE_FILE ]] || fail 'installation retained'
[[ ! -e $ENGINE/container && ! -e $ENGINE/network && ! -e $ENGINE/volume ]] || fail 'Docker resources retained'
grep -E '(^| )(stop|rm)( |$)' "$MOCK_LOG" > "$work/changes"
printf 'stop %s\nrm %s\nnetwork rm %s\nvolume rm example_mysql84_data\n' "$CID" "$CID" "$NID" | cmp - "$work/changes"
grep -q 'installation directory removed; shared Docker images retained' "$work/result"
printf 'PASS exact deletion set, dry-run, shared image aliases and inactive installation\n'

fixture
KEEP_DATA=1
attempt success
[[ ! -e $ENGINE/container && ! -e $ENGINE/network && -f $ENGINE/volume ]] || fail 'keep-data scope'
[[ -f $ROOT/.env && -f $STATE_FILE && -f $EASHELL_CLI_TARGET ]] || fail 'keep-data lost state'
KEEP_DATA=0
attempt success
[[ ! -e $ROOT && ! -e $ENGINE/volume ]] || fail 'recorded volume after keep-data'
printf 'PASS keep-data and subsequent cleanup\n'

fixture
for FAULT in config query inspect references shared other-root orphan undeclared replaced nonce forged; do
  attempt failure
  untouched
done
KEEP_DATA=1 FAULT=other-root
attempt failure
untouched
KEEP_DATA=0 FAULT=''
printf '%s\n' "$work/other" > "$SYSTEM_STATE_FILE"
attempt failure
untouched
rm -- "$SYSTEM_STATE_FILE"
printf '%s\n' "$work/other" > "$STATE_FILE"
attempt failure
untouched
printf '%s\n' "$ROOT" > "$STATE_FILE"
ln -s "$ROOT" "$work/alias"
( ROOT=$work/alias; attempt failure; untouched )
( EASHELL_CLI_TARGET=$work/other/easyshell; attempt failure; untouched )
( export EASHELL_UNINSTALL_COMMAND=$work/other/easyshell; attempt failure; untouched )
( REQUESTED_ACTION=uninstall; TARGET_DIR=$work/missing; if instance_dir; then fail 'missing target redirected'; fi )
printf 'PASS ambiguous project, foreign resources, root and CLI state, failed queries\n'

printf '# EasyShell command line interface (legacy)\n' > "$EASHELL_CLI_TARGET"
attempt failure
untouched
rm -- "$EASHELL_CLI_TARGET"
ln -s "$work/other/easyshell" "$EASHELL_CLI_TARGET"
attempt failure
untouched
[[ -L $EASHELL_CLI_TARGET ]] || fail 'removed CLI symlink'
fixture
ln -s "$work/other" "$ROOT/another-installation"
attempt failure
untouched
rm -- "$ROOT/another-installation" "$ROOT/.easyshell-ownership.json"
attempt failure
untouched
printf 'PASS legacy command, symlinks and missing ownership records\n'

for fault in changed network-rm volume-rm silent; do
  fixture
  FAULT=$fault
  attempt failure
  [[ -e $ENGINE/volume && -f $ROOT/.env && -f $EASHELL_CLI_TARGET && -f $STATE_FILE ]] || fail "$fault lost recovery state"
  if [[ $fault == changed ]]; then [[ -e $ENGINE/container ]] || fail 'removed changed container'; fi
done
fixture system
SUDO="$work/bin/sudo"
attempt failure
[[ -f $ROOT/late-file && ! -e $ENGINE/volume ]] || fail 'directory failure did not preserve late file'
printf 'PASS changed ownership, deletion failures and final directory failure\n'
