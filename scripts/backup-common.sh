#!/usr/bin/env bash
# Shared only by the Docker delivery scripts. Never enable xtrace: backups contain secrets.
set +x
set -Eeuo pipefail
umask 077

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
dc() {
  local args=() file
  for file in "${compose_files[@]}"; do args+=(-f "$file"); done
  local cmd=(docker compose --project-name "$project" --project-directory "$compose_dir" "${args[@]}")
  if [[ -n "$clock_override" ]]; then
    "${cmd[@]}" -f - "$@" <<< "$clock_override"
  else
    "${cmd[@]}" "$@"
  fi
}
quiet() { "$@" >/dev/null 2>&1; }
usage() {
  cat <<'EOF'
Usage: bash scripts/upgrade.sh --project NAME --compose-file PATH [--compose-file PATH...] --backup-dir NEW_PATH
       --server-image REPO:VERSION --web-image REPO:VERSION --sandbox-image REPO:VERSION
       [--app-only] [--dry-run] [--maintenance-confirmed] [--health-timeout SECONDS]
Backup only: bash scripts/backup.sh --project NAME --compose-file PATH --backup-dir NEW_PATH
       [--dry-run] [--maintenance-confirmed]
Image digests (REPO@sha256:...) are also accepted. No latest or implicit tags.
--dry-run performs read-only Docker preflight; never stops, pulls, creates or starts.
--maintenance-confirmed attests external writers/ingress are fenced and activity is reviewed.
EOF
}
parse_args() {
  project='' backup_dir='' dry_run=0 maintenance=0 timeout=240 app_only=0 clock_override=''
  compose_files=()
  server_image='' web_image='' sandbox_image=''
  while (($#)); do
    case "$1" in
      --dry-run) dry_run=1; shift ;;
      --app-only) app_only=1; shift ;;
      --maintenance-confirmed) maintenance=1; shift ;;
      --help|-h) usage; exit 0 ;;
      --project|--compose-file|--backup-dir|--server-image|--web-image|--sandbox-image|--health-timeout)
        (($# >= 2)) || die "missing value for $1"
        case "$1" in
          --project) project=$2 ;; --compose-file) compose_files+=("$2") ;;
          --backup-dir) backup_dir=$2 ;; --server-image) server_image=$2 ;;
          --web-image) web_image=$2 ;; --sandbox-image) sandbox_image=$2 ;;
          --health-timeout) timeout=$2 ;;
        esac
        shift 2 ;;
      *) die "unknown option: $1" ;;
    esac
  done
  [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || die 'explicit original Compose project required'
  [[ ${#compose_files[@]} -gt 0 && -n "$backup_dir" ]] || die 'compose file and new backup directory required'
  [[ ! -e "$backup_dir" ]] || die 'backup directory must not already exist'
  [[ "$timeout" =~ ^[1-9][0-9]*$ && ${#timeout} -le 5 ]] || die 'invalid health timeout'
  compose_dir=$(cd "$(dirname "${compose_files[0]}")" && pwd)
  local i
  for i in "${!compose_files[@]}"; do
    [[ -f "${compose_files[$i]}" ]] || die "compose file not found: ${compose_files[$i]}"
    if [[ "${compose_files[$i]}" != /* ]]; then
      compose_files[$i]="$compose_dir/$(basename "${compose_files[$i]}")"
    fi
  done
  for tool in docker python3 sha256sum tar; do command -v "$tool" >/dev/null || die "missing tool: $tool"; done
}
fixed_image() {
  python3 - "$1" <<'PY'
import re, sys
s = sys.argv[1]
ok = bool(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:/-]*@sha256:[a-f0-9]{64}', s))
if not ok and re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._:/-]*:[A-Za-z0-9_][A-Za-z0-9_.-]*', s):
    tag = s.rsplit(':', 1)[1]
    ok = bool(re.fullmatch(r'v?[0-9]+\.[0-9]+\.[0-9]+(?:[-.][A-Za-z0-9_.-]+)?', tag))
sys.exit(0 if ok else 1)
PY
}
cid() { dc ps --all -q "$1"; }
inspect() { docker inspect --format "$1" "$2"; }
health() { inspect '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$1"; }
preflight() {
  quiet docker info || die 'Docker daemon unavailable'
  quiet docker compose version || die 'Docker Compose v2 required'
  # Parse in memory; never print/store resolved config (it can contain credentials).
  local config config_script
  if ((app_only)); then
    config_script='
import json,sys
c=json.load(sys.stdin); s=c["services"]
db=s["easyshell-mysql"].get("environment",{}).get("MYSQL_DATABASE","easyshell")
server=s["easyshell-server"].get("environment",{})
assert server.get("MYSQL_HOST")=="easyshell-mysql", "external DB unsupported"
assert server.get("MYSQL_DATABASE","easyshell")==db, "database mismatch"
print(db)
for key in ("mysql84_data","db_root_secret","easyshell_secrets","redis_data","sandbox_secrets","sandbox_state","chat_attachments"):
 print(c.get("volumes",{}).get(key,{}).get("name", "-"))
'
  else
    config_script='
import json,sys
c=json.load(sys.stdin); s=c["services"]
db=s["easyshell-mysql"].get("environment",{}).get("MYSQL_DATABASE","easyshell")
server=s["easyshell-server"].get("environment",{})
assert server.get("MYSQL_HOST")=="easyshell-mysql", "external DB unsupported"
assert server.get("MYSQL_DATABASE","easyshell")==db, "database mismatch"
assert server.get("SPRING_FLYWAY_LOCATIONS")=="classpath:db/finalmigration"
assert server.get("SPRING_PROFILES_ACTIVE")=="workspace-final", "final migration chain requires workspace-final profile"
assert server.get("SPRING_JPA_HIBERNATE_DDL_AUTO")=="none"
assert server.get("EASYSHELL_AI_ATTACHMENTS_DIRECTORY")=="/var/lib/easyshell/chat-attachments"
for service,target,key in (("easyshell-mysql","/var/lib/mysql","mysql84_data"),("easyshell-mysql","/secrets","db_root_secret"),("easyshell-server","/secrets","easyshell_secrets"),("easyshell-redis","/data","redis_data"),("easyshell-server","/var/lib/easyshell/chat-attachments","chat_attachments")):
 mounts=[v for v in s[service].get("volumes",[]) if v.get("target")==target]
 assert len(mounts)==1 and mounts[0].get("type")=="volume" and mounts[0].get("source")==key
print(db)
for key in ("mysql84_data","db_root_secret","easyshell_secrets","redis_data","sandbox_secrets","sandbox_state","chat_attachments"):
 print(c.get("volumes",{}).get(key,{}).get("name", "-"))
'
  fi
  config=$(dc config --format json 2>/dev/null | python3 -c "$config_script" 2>/dev/null) || die 'cannot resolve supported Compose configuration' 
  mapfile -t fields <<< "$config"
  db=${fields[0]}
  [[ "$db" =~ ^[A-Za-z0-9_]+$ ]] || die 'unsupported database name'
  volume_keys=(mysql84_data db_root_secret easyshell_secrets redis_data sandbox_secrets sandbox_state chat_attachments)
  volumes=("${fields[@]:1}")
  mysql=$(cid easyshell-mysql); server=$(cid easyshell-server); redis=$(cid easyshell-redis)
  [[ -n "$mysql" && -n "$server" && -n "$redis" && "$mysql$server$redis" != *$'\n'* ]] || die 'original single-instance mysql/server/redis containers required'
  for spec in "$mysql:easyshell-mysql" "$server:easyshell-server" "$redis:easyshell-redis"; do
    local id=${spec%%:*} service=${spec#*:}
    [[ $(inspect '{{index .Config.Labels "com.docker.compose.project"}}' "$id") == "$project" ]] || die 'container project mismatch'
    [[ $(inspect '{{index .Config.Labels "com.docker.compose.service"}}' "$id") == "$service" ]] || die 'container service mismatch'
  done
  [[ $(health "$mysql") == 'running healthy' ]] || die 'original MySQL must be running and healthy'
  [[ $(health "$redis") == 'running healthy' ]] || die 'original Redis must be running and healthy'
  for i in "${!volumes[@]}"; do
    local vol=${volumes[$i]} key=${volume_keys[$i]}
    if [[ "$vol" == '-' ]] || ! quiet docker volume inspect "$vol"; then
      ((i >= 4)) || die "missing original $key volume; refusing empty replacement"
      volumes[$i]='-'; continue
    fi
    [[ $(docker volume inspect --format '{{index .Labels "com.docker.compose.project"}}' "$vol") == "$project" ]] || die "volume project mismatch: $key"
    [[ $(docker volume inspect --format '{{index .Labels "com.docker.compose.volume"}}' "$vol") == "$key" ]] || die "volume label mismatch: $key"
  done
  [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}' "$mysql") == "${volumes[0]}" ]] || die 'mysql mount differs from target Compose'
  [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/secrets"}}{{.Name}}{{end}}{{end}}' "$mysql") == "${volumes[1]}" ]] || die 'mysql secrets mount differs'
  [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/secrets"}}{{.Name}}{{end}}{{end}}' "$server") == "${volumes[2]}" ]] || die 'server secrets mount differs'
  [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Name}}{{end}}{{end}}' "$redis") == "${volumes[3]}" ]] || die 'redis mount differs'
  local attachment_mount attachment_directory
  attachment_mount=$(inspect '{{range .Mounts}}{{if eq .Destination "/var/lib/easyshell/chat-attachments"}}{{.Name}}{{end}}{{end}}' "$server")
  attachment_directory=$(inspect '{{json .Config.Env}}' "$server" | python3 -c 'import json,sys; print("\n".join(v for v in json.load(sys.stdin) if v.startswith("EASYSHELL_AI_ATTACHMENTS_DIRECTORY=")))')
  if [[ -n "$attachment_mount" ]]; then
    [[ ${volumes[6]} != '-' && "$attachment_mount" == "${volumes[6]}" ]] || die 'existing attachment volume missing or mount differs'
    [[ "$attachment_directory" == 'EASYSHELL_AI_ATTACHMENTS_DIRECTORY=/var/lib/easyshell/chat-attachments' ]] || die 'existing attachment directory differs; migrate files before upgrade'
  else
    [[ -z "$attachment_directory" ]] || die 'unmanaged attachment directory configured; preserve and migrate files before upgrade'
    # Old 1.1.2 has no attachment storage. Refuse unmounted development-era files.
    quiet docker exec "$server" sh -ec 'test ! -d /opt/easyshell/data/chat-attachments || test -z "$(find /opt/easyshell/data/chat-attachments -mindepth 1 -print -quit)"' || die 'cannot establish empty legacy attachment directory; preserve files before upgrade'
  fi
  local initializer sandbox
  initializer=$(cid easyshell-secrets)
  if [[ -n "$initializer" ]]; then
    [[ $(inspect '{{.State.Running}}' "$initializer") == false ]] || die 'secret initializer is still writing'
  fi
  sandbox=$(cid easyshell-code-sandbox)
  if [[ -n "$sandbox" ]]; then
    [[ ${volumes[4]} != '-' && ${volumes[5]} != '-' ]] || die 'existing Sandbox volumes missing'
    [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/run/secrets"}}{{.Name}}{{end}}{{end}}' "$sandbox") == "${volumes[4]}" ]] || die 'Sandbox secrets mount differs'
    [[ $(inspect '{{range .Mounts}}{{if eq .Destination "/var/lib/easyshell-code"}}{{.Name}}{{end}}{{end}}' "$sandbox") == "${volumes[5]}" ]] || die 'Sandbox state mount differs'
  fi
  helper_image=$(inspect '{{.Image}}' "$mysql")
  quiet docker exec "$mysql" sh -ec 'command -v mysql; command -v mysqldump; command -v tar; test -s /secrets/db_password; test -s /secrets/db_app_password; test -d /var/lib/mysql/mysql' || die 'missing database tools, initialized data or original database secrets'
  quiet docker exec "$server" sh -ec 'test -s /secrets/encryption_key; test -s /secrets/jwt_secret; test -s /secrets/setup_token' || die 'missing application encryption or authentication secrets'
  mysql_version=$(docker exec "$mysql" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot -Nse "SELECT VERSION()"' 2>/dev/null) || die 'MySQL authentication/version probe failed'
  [[ "$mysql_version" =~ ^8\.(0|4)\.[0-9]+ ]] || die 'only MySQL 8.0.x/8.4.x is supported; separate database-engine upgrades'
  if (( ! app_only )); then
    local count
    count=$(docker exec "$mysql" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --database "$1" -Nse "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type=0x42415345205441424c45"' sh "$db" 2>/dev/null) || die 'database census failed'
    [[ "$count" =~ ^[0-9]+$ ]] && ((count >= 22)) || die 'database is empty/incomplete; refusing upgrade'
    local intermediate
    intermediate=$(docker exec "$mysql" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --database "$1" -Nse "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND (table_name IN (0x686f73745f61636c5f7374617465,0x686f73745f61636c5f6772616e74,0x776f726b666c6f775f72756e5f76335f6269727468) OR table_name LIKE 0x61695f7465616d5f25)"' sh "$db" 2>/dev/null) || die 'development schema admission probe failed'
    [[ "$intermediate" == 0 ]] || die 'unreleased development schema rejected; do not Flyway repair or install intermediate versions; use a separately reviewed data conversion'
  fi
  printf 'Preflight passed: project=%s MySQL=%s; schema admission remains the application baseline guard.\n' "$project" "$mysql_version"
}
stop_writers() {
  maintenance_started=1
  quiet dc stop easyshell-web easyshell-server || die 'failed to stop application writers'
  [[ $(inspect '{{.State.Running}}' "$server") == false ]] || die 'server still running'
  # Freeze ancillary state for matching Redis/Sandbox archives.
  local sandbox
  sandbox=$(cid easyshell-code-sandbox)
  if [[ -n "$sandbox" ]]; then quiet dc stop easyshell-code-sandbox || die 'Sandbox stop failed'; fi
  quiet dc stop easyshell-redis || die 'Redis stop failed'
  [[ $(inspect '{{.State.Running}}' "$redis") == false ]] || die 'Redis still running'
}
make_backup() {
  mkdir -p -- "$backup_dir"
  chmod 700 -- "$backup_dir"
  printf 'incomplete\n' > "$backup_dir/INCOMPLETE"
  # Password is read only inside the existing DB container; never a CLI argument or host log.
  docker exec "$mysql" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysqldump -uroot --single-transaction --quick --routines --events --triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --databases "$1"' sh "$db" > "$backup_dir/database.sql" 2>/dev/null || die 'database dump failed'
  [[ -s "$backup_dir/database.sql" ]] || die 'database dump empty'
  for i in "${!volumes[@]}"; do
    ((i != 0)) || continue
    [[ ${volumes[$i]} != '-' ]] || continue
    docker run --rm --pull never --network none --read-only --user 0 --entrypoint tar \
      --mount "type=volume,src=${volumes[$i]},dst=/data,readonly" "$helper_image" \
      -C /data -cf - . > "$backup_dir/${volume_keys[$i]}.tar" 2>/dev/null || die "archive failed: ${volume_keys[$i]}"
    tar -tf "$backup_dir/${volume_keys[$i]}.tar" >/dev/null || die 'invalid volume archive'
  done
  {
    printf 'project=%s\ndatabase=%s\nmysql_version=%s\n' "$project" "$db" "$mysql_version"
    for i in "${!volumes[@]}"; do printf '%s=%s\n' "${volume_keys[$i]}" "${volumes[$i]}"; done
    for service in easyshell-mysql easyshell-redis easyshell-server easyshell-web easyshell-code-sandbox; do
      local id; id=$(cid "$service")
      [[ -n "$id" ]] || continue
      printf '%s ' "$service"
      inspect '{{.Config.Image}} {{.Image}}' "$id"
    done
  } > "$backup_dir/manifest.txt"
  (cd "$backup_dir"; sha256sum database.sql *.tar manifest.txt > SHA256SUMS)
  rm -- "$backup_dir/INCOMPLETE"
  printf 'Backup complete (private, unencrypted): %s\n' "$backup_dir"
}
failure() {
  local rc=$?
  trap - EXIT
  if ((rc != 0)); then
    if (( ${maintenance_started:-0} )); then
      quiet dc stop easyshell-web easyshell-server easyshell-code-sandbox || true
      printf 'FAILED during maintenance. Application remains stopped; no automatic rollback.\n' >&2
    else printf 'FAILED before maintenance; no application stop requested.\n' >&2; fi
  fi
  exit "$rc"
}
