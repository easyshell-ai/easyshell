#!/usr/bin/env bash
# EasyShell single entry point: fresh install, in-place update, status and uninstall.
# MySQL is always 8.4; an existing 8.0 data directory is exported into a new volume.
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" 2>/dev/null && pwd || pwd)"
if [[ ! -f "$ROOT/docker-compose.yml" ]]; then
  # Remote one-line installation: download, verify and unpack a release bundle first.
  BASE="${EASYSHELL_RELEASE_URL:-https://github.com/easyshell-ai/easyshell/releases/latest/download}"
  DIR="${EASYSHELL_DIR:-$HOME/easyshell}"
  TMP=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-install.XXXXXX")
  trap 'rm -rf "$TMP"' EXIT
  echo "==> downloading EasyShell deployment bundle from $BASE"
  curl -fsSL "$BASE/easyshell-deploy.tar.gz" -o "$TMP/easyshell-deploy.tar.gz"
  curl -fsSL "$BASE/SHA256SUMS" -o "$TMP/SHA256SUMS"
  (cd "$TMP" && grep ' easyshell-deploy.tar.gz$' SHA256SUMS | sha256sum -c -)
  mkdir -p "$DIR"
  tar -xzf "$TMP/easyshell-deploy.tar.gz" -C "$DIR" --strip-components=1
  exec "$DIR/install.sh" "$@"
fi
cd "$ROOT"

COMPOSE_FILE="docker-compose.yml"
BUILD=0
ACTION=""
for arg in "$@"; do
  case "$arg" in
    ""|install) ACTION="auto" ;;
    update) ACTION="update" ;;
    --build) BUILD=1; ACTION="${ACTION:-auto}" ;;
    status) ACTION="status" ;;
    uninstall|--down) ACTION="uninstall" ;;
    -h|--help) ACTION="help" ;;
    *) echo "unknown option: $arg" >&2; exit 2 ;;
  esac
done
ACTION="${ACTION:-auto}"

say() {
  case "${LANG:-en}" in
    zh*) printf '%s\n' "$1" ;;
    *) printf '%s\n' "$2" ;;
  esac
}
die() { say "$1" "$2" >&2; exit 1; }
compose() { docker compose --project-directory "$ROOT" -f "$COMPOSE_FILE" "$@"; }
project_name() {
  local p
  p=$(grep -E '^COMPOSE_PROJECT_NAME=' .env 2>/dev/null | tail -1 | cut -d= -f2- || true)
  [[ -n "$p" ]] || p=$(basename "$ROOT" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_-')
  printf '%s' "$p"
}
volume_exists() { docker volume inspect "$1" >/dev/null 2>&1; }
wait_healthy() {
  local service="$1" deadline=$((SECONDS + 240)) id state
  while ((SECONDS < deadline)); do
    id=$(compose ps -q "$service" 2>/dev/null || true)
    if [[ -n "$id" ]]; then
      state=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$id" 2>/dev/null || true)
      [[ "$state" == healthy || "$state" == running ]] && return 0
    fi
    sleep 2
  done
  return 1
}
require_new_install_environment() {
  command -v docker >/dev/null 2>&1 || die "需要 Docker。" "Docker is required."
  docker compose version >/dev/null 2>&1 || die "需要 Docker Compose v2。" "Docker Compose v2 is required."
  local free_kb
  free_kb=$(df -Pk "$ROOT" | awk 'NR==2 {print $4}')
  ((free_kb >= 2 * 1024 * 1024)) || die "磁盘可用空间不足 2GB。" "At least 2GB of free disk space is required."
  [[ -f .env ]] || cp .env.example .env
  local web server mysql redis
  web=$(grep -E '^WEB_PORT=' .env | tail -1 | cut -d= -f2- || true); web=${web:-18880}
  server=$(grep -E '^SERVER_PORT=' .env | tail -1 | cut -d= -f2- || true); server=${server:-18080}
  mysql=$(grep -E '^MYSQL_PORT=' .env | tail -1 | cut -d= -f2- || true); mysql=${mysql:-13306}
  redis=$(grep -E '^REDIS_PORT=' .env | tail -1 | cut -d= -f2- || true); redis=${redis:-16379}
  for port in "$web" "$server" "$mysql" "$redis"; do
    if command -v ss >/dev/null 2>&1 && ss -ltn 2>/dev/null | grep -q ":${port} "; then
      die "端口 ${port} 已被占用。" "Port ${port} is already in use."
    fi
  done
}
print_ready() {
  local web server
  web=$(grep -E '^WEB_PORT=' .env | tail -1 | cut -d= -f2- || true); web=${web:-18880}
  server=$(grep -E '^SERVER_PORT=' .env | tail -1 | cut -d= -f2- || true); server=${server:-18080}
  cat <<TXT

EasyShell is up.

  URL:            http://localhost:${web}
  First install:  open /setup and create your first login account.
  Setup token:    read /secrets/setup_token inside easyshell-server.
  Server health:  http://127.0.0.1:${server}/actuator/health
  Stop:           ./install.sh uninstall
TXT
}
new_install() {
  require_new_install_environment
  if ((BUILD)); then COMPOSE_FILE="docker-compose.build.yml"; fi
  say "==> 正在启动 EasyShell（首次启动会生成密钥）" "==> starting EasyShell (secrets are generated on first boot)"
  if ((BUILD)); then compose build; fi
  compose up -d
  wait_healthy easyshell-server || die "服务未在时限内健康，请查看 docker logs easyshell-server。" "Server did not become healthy; check docker logs easyshell-server."
  print_ready
}
mysql_version() {
  local id
  id=$(compose ps -q easyshell-mysql 2>/dev/null || true)
  [[ -n "$id" ]] || return 1
  docker exec "$id" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot -Nse "SELECT VERSION()"' 2>/dev/null
}
mysql_checksums() {
  local id="$1" out="$2" db
  db=$(grep -E '^MYSQL_DATABASE=' .env | tail -1 | cut -d= -f2- || true); db=${db:-easyshell}
  : > "$out"
  for table in sys_user agent script task job workflow workflow_run workflow_node_run workflow_approval audit_log; do
    docker exec "$id" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --database "'"$db"'" -Nse "CHECKSUM TABLE \`'"$table"'\`"' 2>/dev/null >> "$out" || true
  done
}
migrate_mysql84() {
  local project old_container old_volume old_image backup_dir dump checksums_before checksums_after db
  project=$(project_name); old_container="easyshell-mysql"
  docker inspect "$old_container" >/dev/null 2>&1 || die "找不到旧的 MySQL 容器。" "Existing MySQL container not found."
  old_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}' "$old_container")
  old_image=$(docker inspect -f '{{.Config.Image}}' "$old_container")
  backup_dir="$ROOT/backups/mysql84-$(date -u +%Y%m%dT%H%M%SZ)"
  mkdir -p "$backup_dir"; chmod 700 "$backup_dir"
  db=$(grep -E '^MYSQL_DATABASE=' .env | tail -1 | cut -d= -f2- || true); db=${db:-easyshell}
  say "==> 正在导出旧 MySQL 8.0 数据到 $backup_dir" "==> exporting the existing MySQL 8.0 database to $backup_dir"
  docker exec "$old_container" sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysqldump -uroot --single-transaction --quick --routines --events --triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --databases "'"$db"'"' > "$backup_dir/database.sql"
  checksums_before="$backup_dir/checksums-before.txt"; mysql_checksums "$old_container" "$checksums_before"
  compose stop easyshell-web easyshell-server >/dev/null 2>&1 || true
  compose stop easyshell-mysql >/dev/null 2>&1 || true
  docker rename "$old_container" "easyshell-mysql80-backup"
  if ! compose up -d --no-deps --no-build easyshell-secrets >/dev/null || ! compose up -d --no-deps --no-build easyshell-mysql >/dev/null || ! wait_healthy easyshell-mysql; then
    rollback_mysql84 "$old_volume" "$old_image" "$backup_dir"
  fi
  if ! docker exec -i easyshell-mysql sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot' < "$backup_dir/database.sql"; then
    rollback_mysql84 "$old_volume" "$old_image" "$backup_dir"
  fi
  checksums_after="$backup_dir/checksums-after.txt"; mysql_checksums easyshell-mysql "$checksums_after"
  if ! diff -u "$checksums_before" "$checksums_after" >/dev/null; then
    say "==> 校验失败，正在回退到原卷和 8.0" "==> verification failed; rolling back to the original volume and 8.0"
    rollback_mysql84 "$old_volume" "$old_image" "$backup_dir"
  fi
  printf 'original_volume=%s\nbackup=%s\n' "$old_volume" "$backup_dir" > "$backup_dir/rollback.txt"
  say "==> 数据库已迁移到 MySQL 8.4；原卷 $old_volume 未删除" "==> database migrated to MySQL 8.4; original volume $old_volume is retained"
}
rollback_mysql84() {
  local old_volume="$1" old_image="$2" backup_dir="$3"
  say "==> 正在恢复 MySQL 8.0 和原卷" "==> restoring MySQL 8.0 and the original volume"
  compose rm -sf easyshell-mysql >/dev/null 2>&1 || true
  docker rm -f easyshell-mysql >/dev/null 2>&1 || true
  if docker inspect easyshell-mysql80-backup >/dev/null 2>&1; then
    docker rename easyshell-mysql80-backup easyshell-mysql
    docker start easyshell-mysql >/dev/null || true
  fi
  say "回退信息已写入 $backup_dir/rollback.txt；应用镜像需按发布说明切回旧版。" "Rollback details are in $backup_dir/rollback.txt; switch the application images back per the release notes."
  exit 1
}
update_install() {
  [[ -f .env ]] || die "安装目录缺少 .env。" "The installation directory has no .env."
  local version
  version=$(mysql_version || true)
  if [[ "$version" == 8.0.* ]]; then
    migrate_mysql84
  elif [[ -z "$version" ]]; then
    if volume_exists "$(project_name)_mysql_data"; then
      migrate_mysql84
    else
      die "无法读取 MySQL 版本，且找不到旧数据卷。" "Cannot determine the MySQL version and no legacy data volume was found."
    fi
  elif [[ "$version" != 8.4.* ]]; then
    die "不支持的 MySQL 版本：$version" "Unsupported MySQL version: $version"
  fi
  if ((BUILD)); then COMPOSE_FILE="docker-compose.build.yml"; compose build; fi
  compose pull --quiet 2>/dev/null || true
  compose up -d --remove-orphans
  wait_healthy easyshell-server || die "更新后服务未健康。" "The updated server did not become healthy."
  say "==> 已是最新版本" "==> already up to date"
}
status_install() {
  [[ -f .env ]] || die "尚未安装。" "EasyShell is not installed here."
  local version
  version=$(mysql_version || echo unknown)
  printf 'project=%s\nmysql=%s\nserver=' "$(project_name)" "$version"
  compose ps --format '{{.Name}} {{.Status}}' 2>/dev/null || true
  curl -fsS "http://127.0.0.1:$(grep -E '^SERVER_PORT=' .env | tail -1 | cut -d= -f2- || echo 18080)/actuator/health" 2>/dev/null || true
  echo
}
uninstall_install() {
  compose down
  say "已停止并删除容器，数据卷保留。" "Containers removed; data volumes are kept."
}

case "$ACTION" in
  help) sed -n '1,32p' "$0" ;;
  status) status_install ;;
  uninstall) uninstall_install ;;
  install) new_install ;;
  update) update_install ;;
  auto)
    env_exists=0; secrets_exists=0
    [[ -f .env ]] && env_exists=1
    volume_exists "$(project_name)_easyshell_secrets" && secrets_exists=1
    if ((env_exists && secrets_exists)); then update_install
    elif ((!env_exists && !secrets_exists)); then new_install
    else die "安装状态不一致：.env 与 secrets 卷只有一个存在，请先检查目录。" "Inconsistent installation: only one of .env and the secrets volume exists."
    fi ;;
esac
