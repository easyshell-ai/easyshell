#!/usr/bin/env bash
# EasyShell 2.x installation, update, status and uninstall entry point.
# Official one-line install: curl -fsSL https://easyshell.ai/install.sh | bash
# Source tree: ./install.sh [install|update|status|uninstall] [options]
# Release bundle: the same script downloads and verifies the matching bundle.
# This installer stays on the 2.x major line; 3.x uses a separate entry point.
set -Eeuo pipefail
umask 077

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" 2>/dev/null && pwd)" || ROOT="$(pwd)"
BUNDLED_VERSION=""
if [[ -r "$ROOT/VERSION" ]]; then
  BUNDLED_VERSION="$(tr -d '[:space:]' < "$ROOT/VERSION")"
fi
ACTION="auto"
REQUESTED_ACTION="auto"
TARGET_DIR=""
PRODUCT_VERSION="${EASHELL_VERSION:-}"
DRY_RUN=0
PRINT_OS=0
INSTALL_DOCKER="${EASHELL_INSTALL_DOCKER:-0}"
MAINTENANCE=0
BUILD=0
KEEP_DATA=0
ASSUME_YES=0
COMPOSE_FILE="docker-compose.yml"
COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
PROJECT=""
BACKUP_DIR=""
OLD_SERVER_IMAGE=""
OLD_WEB_IMAGE=""
OLD_SANDBOX_IMAGE=""
OLD_MYSQL_IMAGE=""
OLD_SECRETS_VOLUME=""
OLD_REDIS_VOLUME=""
OLD_SANDBOX_SECRETS_VOLUME=""
DB_NAME="easyshell"
HEALTH_TIMEOUT=300
INSTALL_WAIT="${EASHELL_INSTALL_WAIT:-900}"
OS_FAMILY=""
OS_UBUNTU_CODENAME=""
INIT_SYSTEM=""
if [[ ${EUID:-$(id -u)} -eq 0 ]]; then SUDO=""; elif command -v sudo >/dev/null 2>&1; then SUDO="sudo"; else SUDO=""; fi
STATE_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/easyshell"
STATE_FILE="$STATE_DIR/install-dir"
SYSTEM_STATE_FILE=/etc/easyshell/install-dir
INSTANCE_FOUND=0

say() {
  case "${LANG:-en}" in
    zh*) printf '%s\n' "$1" ;;
    *) printf '%s\n' "$2" ;;
  esac
}
prompt() {
  case "${LANG:-en}" in
    zh*) printf '%s' "$1" ;;
    *) printf '%s' "$2" ;;
  esac
}
is_semver() {
  [[ "${1:-}" =~ ^[0-9]+\.[0-9]+\.[0-9]+([.-][A-Za-z0-9_.-]+)?$ ]]
}
die() { say "$1" "$2" >&2; exit 1; }

banner() {
  cat <<'BANNER'
 _____                ____  _          _ _
| ____|__ _ ___ _   _/ ___|| |__   ___| | |
|  _| / _` / __| | | \___ \| '_ \ / _ \ | |
| |__| (_| \__ \ |_| |___) | | | |  __/ | |
|_____\__,_|___/\__, |____/|_| |_|\___|_|_|
                |___/
EasyShell — self-hosted AI operations workspace
BANNER
}

banner_enabled() {
  [[ "${EASHELL_NO_BANNER:-0}" == "1" ]] && return 1
  case "${REQUESTED_ACTION:-auto}" in
    install|update|start|restart|auto) return 0 ;;
    *) return 1 ;;
  esac
}

resolve_latest_2x_version() {
  command -v curl >/dev/null 2>&1 || die "缺少命令：curl" "Missing command: curl"
  command -v python3 >/dev/null 2>&1 || die "缺少命令：python3" "Missing command: python3"
  python3 -c '
import json, re, subprocess
page = 1
latest = None
while True:
    endpoint = f"https://api.github.com/repos/easyshell-ai/easyshell/releases?per_page=100&page={page}"
    releases = json.loads(subprocess.check_output(["curl", "-fsSL", "--max-time", "30", endpoint]))
    if not isinstance(releases, list):
        raise ValueError("unexpected GitHub releases response")
    for release in releases:
        if release["draft"] or release["prerelease"]:
            continue
        match = re.fullmatch(r"v(2\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*))", release["tag_name"])
        uploaded = {asset["name"] for asset in release["assets"] if asset["state"] == "uploaded"}
        # Older installable releases did not also ship a standalone install.sh asset.
        if match and {"easyshell-deploy.tar.gz", "SHA256SUMS"} <= uploaded:
            version = tuple(map(int, match[1].split(".")))
            latest = max(latest, version) if latest is not None else version
    if len(releases) < 100:
        break
    page += 1
if latest is not None:
    print(".".join(map(str, latest)))
' || die "无法读取 EasyShell 最新版本。" "Could not read the latest EasyShell release."
}

select_install_version() {
  if [[ -z "$PRODUCT_VERSION" ]]; then
    if [[ "$ACTION" == "install" && -n "$BUNDLED_VERSION" ]]; then
      PRODUCT_VERSION="$BUNDLED_VERSION"
    else
      PRODUCT_VERSION="$(resolve_latest_2x_version)"
      [[ -n "$PRODUCT_VERSION" ]] || die "没有可用的 EasyShell 2.x 正式版本。" "No stable EasyShell 2.x release is available."
    fi
  fi
  validate_product_version
  export EASHELL_VERSION="$PRODUCT_VERSION"
}

validate_product_version() {
  [[ -n "$PRODUCT_VERSION" ]] || die "无法确定 EasyShell 版本。" "Could not determine the EasyShell version."
  [[ "$PRODUCT_VERSION" =~ ^([0-9]+)\.[0-9]+\.[0-9]+([.-][A-Za-z0-9_.-]+)?$ ]] \
    || die "版本号必须是固定语义版本，例如 2.0.2。" "A fixed semantic version is required, e.g. 2.0.2."
  [[ "${BASH_REMATCH[1]}" == "2" ]] \
    || die "此安装器仅支持 EasyShell 2.x（请求 $PRODUCT_VERSION）；3.x 请使用新的安装入口。" \
         "This installer supports EasyShell 2.x only (requested $PRODUCT_VERSION); use the 3.x installer for a major upgrade."
}

usage() {
  cat <<'EOF'
Usage:
  install.sh [install|update|status|start|stop|restart|logs|url|token|uninstall|help] [options]
  easyshell [install|update|status|start|stop|restart|logs|url|token|uninstall|help]

Options:
  --version <2.x.y>          Fixed product image version (default: latest 2.x release)
  --dir <path>               Installation directory for a release bundle
  --dry-run                  Read-only preflight and plan; no files/containers/volumes
  --install-docker           Allow Docker Engine/Compose installation
  --maintenance-confirmed    Update: confirm writers are fenced and active work reviewed
  --keep-data                Uninstall: remove verified containers and networks only
  --yes                      Uninstall: skip the destructive confirmation prompt
  --print-os                 Print detected OS, architecture, init system and Docker plan
  --build                    Source tree only: use docker-compose.build.yml
  -h, --help                 Show this help

Lifecycle (after installation):
  install.sh start           Start the stack and wait for health
  install.sh stop            Stop containers; volumes and data are kept
  install.sh restart         Restart containers and wait for health
  install.sh logs            Follow the Compose logs
  install.sh url             Print the access and setup URLs
  install.sh token           Print the one-time setup token
  install.sh status          Show version, containers and health
  install.sh uninstall       Remove verified instance resources; shared image references stay
  install.sh uninstall --keep-data
                             Keep data, images and files
  easyshell ...              Same commands from any directory after install

Supported distributions (Docker auto-install):
  Ubuntu 22.04-26.04 and derivatives (Linux Mint, Pop!_OS, Kali, Raspbian)
  Debian 12/13
  RHEL/Rocky/Alma/Oracle 8/9/10, CentOS Stream 9/10, Fedora, Amazon Linux 2/2023
  openSUSE Leap 15.6/16, SLES 15/16, Alpine 3.20+, Arch/Manjaro
  x86_64 or aarch64, Docker Engine 24+ (current 28/29 recommended), Compose v2.20+.
  CentOS 7/8 and other end-of-life releases are best-effort; upstream mirrors may be gone.
  Other distributions work when Docker and Compose v2 are already installed.
  Alpine note: install bash, curl and ca-certificates first:
    apk add --no-cache bash curl ca-certificates

Environment:
  EASHELL_VERSION            Fixed product version (same as --version)
  EASHELL_INSTALL_DOCKER     Set to 1 to allow Docker installation
  EASHELL_COMPOSE_VERSION    Compose plugin version for the fallback download (default: latest)
  EASHELL_INSTALL_WAIT       Maximum seconds to wait for a fresh install to become healthy (default: 900)
EOF
}

parse_args() {
  while (($#)); do
    case "$1" in
      install|auto|update|status|uninstall|start|stop|restart|logs|url|token) ACTION="$1"; REQUESTED_ACTION="$1"; shift ;;
      help) usage; exit 0 ;;
      --version) (($# >= 2)) || die "缺少 --version 参数。" "Missing value for --version."; PRODUCT_VERSION="$2"; shift 2 ;;
      --dir) [[ -n "${2:-}" && -z "$TARGET_DIR" && "${2:-}" != *$'\n'* ]] || die "需要唯一的 --dir 路径。" "Specify one nonempty --dir path."; TARGET_DIR="$2"; shift 2 ;;
      --dry-run) DRY_RUN=1; shift ;;
      --install-docker) INSTALL_DOCKER=1; shift ;;
      --maintenance-confirmed) MAINTENANCE=1; shift ;;
      --keep-data) KEEP_DATA=1; shift ;;
      --yes|-y) ASSUME_YES=1; shift ;;
      --print-os) PRINT_OS=1; shift ;;
      --build) BUILD=1; shift ;;
      -h|--help) usage; exit 0 ;;
      *) die "未知参数：$1" "Unknown option: $1" ;;
    esac
  done
}

say_plan() {
  printf 'EasyShell %s\n  action: %s\n  directory: %s\n  version: %s\n  compose: %s\n  dry-run: %s\n' \
    "$(basename "$0")" "$ACTION" "$ROOT" "${PRODUCT_VERSION:-installed}" "$COMPOSE_FILE" "$DRY_RUN"
}

detect_os() {
  [[ -r /etc/os-release ]] || die "无法读取 /etc/os-release。" "Cannot read /etc/os-release."
  # shellcheck disable=SC1091
  . /etc/os-release
  OS_ID="${ID:-unknown}"
  OS_LIKE="${ID_LIKE:-}"
  OS_VERSION="${VERSION_ID:-}"
  OS_UBUNTU_CODENAME="${UBUNTU_CODENAME:-}"
  OS_CODENAME="${OS_UBUNTU_CODENAME:-${VERSION_CODENAME:-}}"
  OS_MAJOR="${OS_VERSION%%.*}"
  case "$(uname -m)" in
    x86_64|amd64) ARCH=x86_64 ;;
    aarch64|arm64) ARCH=aarch64 ;;
    *) die "仅支持 x86_64/aarch64，当前 $(uname -m)。" "Only x86_64/aarch64 are supported; found $(uname -m)." ;;
  esac

  local id like
  id="${OS_ID,,}"
  like="${OS_LIKE,,}"
  case "$id" in
    ubuntu|debian|linuxmint|pop|elementary|kali|raspbian|neon|zorin|mx|devuan) OS_FAMILY=debian ;;
    rhel|centos|rocky|almalinux|ol|oraclelinux|fedora|amzn|virtuozzo|cloudlinux|scientific) OS_FAMILY=rhel ;;
    opensuse*|sles|sled|suse) OS_FAMILY=suse ;;
    alpine) OS_FAMILY=alpine ;;
    arch|manjaro|endeavouros|garuda) OS_FAMILY=arch ;;
    *)
      case " $like " in
        *" ubuntu "*|*" debian "*) OS_FAMILY=debian ;;
        *" rhel "*|*" centos "*|*" fedora "*) OS_FAMILY=rhel ;;
        *" suse "*) OS_FAMILY=suse ;;
        *" alpine "*) OS_FAMILY=alpine ;;
        *" arch "*) OS_FAMILY=arch ;;
        *) OS_FAMILY=generic ;;
      esac ;;
  esac

  if [[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1; then
    INIT_SYSTEM=systemd
  elif command -v rc-service >/dev/null 2>&1 || [[ -x /sbin/openrc ]]; then
    INIT_SYSTEM=openrc
  elif command -v service >/dev/null 2>&1; then
    INIT_SYSTEM=sysv
  else
    INIT_SYSTEM=none
  fi

  if [[ "$OS_FAMILY" == generic ]]; then
    say "未识别的发行版：$OS_ID $OS_VERSION；如果 Docker 和 Compose 已安装可继续。" \
        "Unrecognized distribution: $OS_ID $OS_VERSION; continue if Docker and Compose are installed." >&2
  fi
  case "$id:$OS_MAJOR" in
    centos:7|centos:8|rhel:7|debian:10|debian:11|ubuntu:18.04|ubuntu:20.04)
      say "提示：$OS_ID $OS_VERSION 已停止维护；上游软件源可能不可用，建议先升级系统。" \
          "Note: $OS_ID $OS_VERSION is end-of-life; upstream mirrors may be unavailable. Upgrade if possible." >&2 ;;
  esac
}

docker_install_plan() {
  case "$OS_FAMILY" in
    debian)
      local base=debian
      case "$OS_ID" in ubuntu|linuxmint|pop|elementary|neon|zorin) base=ubuntu ;; esac
      if [[ "$OS_ID" == kali || -z "$OS_CODENAME" ]]; then
        printf 'get.docker.com then distro packages'
      else
        printf 'Docker CE apt repo %s/%s then get.docker.com/distro packages' "$base" "$OS_CODENAME"
      fi ;;
    rhel)
      case "$OS_ID" in
        fedora) printf 'Docker CE dnf repo fedora then moby-engine/get.docker.com' ;;
        amzn) printf 'distro docker package then get.docker.com' ;;
        *) printf 'Docker CE dnf/yum repo centos then distro package/get.docker.com' ;;
      esac ;;
    suse) printf 'zypper docker then Compose plugin' ;;
    alpine) printf 'apk docker then Compose plugin' ;;
    arch) printf 'pacman docker then Compose plugin' ;;
    *) printf 'unsupported; preinstall Docker 24+ and Compose v2.20+' ;;
  esac
}

print_os() {
  printf 'os_id=%s\nos_like=%s\nos_version=%s\nos_major=%s\nos_codename=%s\nos_family=%s\narch=%s\ninit=%s\ndocker_plan=%s\n' \
    "$OS_ID" "$OS_LIKE" "$OS_VERSION" "$OS_MAJOR" "$OS_CODENAME" "$OS_FAMILY" "$ARCH" "$INIT_SYSTEM" "$(docker_install_plan)"
}


require_commands() {
  ((DRY_RUN)) && return 0
  local tool
  for tool in curl tar sha256sum python3 ss; do
    command -v "$tool" >/dev/null || die "缺少命令：$tool" "Missing command: $tool"
  done
}

ensure_base_commands() {
  local missing=0 tool
  for tool in curl tar sha256sum python3 ss; do
    command -v "$tool" >/dev/null 2>&1 || missing=1
  done
  ((missing)) || return 0
  if ((DRY_RUN)); then
    say "dry-run：缺少基础依赖，将安装 curl、tar、coreutils、python3、iproute2。" \
        "dry-run: base dependencies are missing; would install curl, tar, coreutils, python3 and iproute2."
    return 0
  fi
  if [[ ${EUID:-$(id -u)} -ne 0 && -z "$SUDO" ]]; then
    die "缺少基础命令，且当前用户没有 sudo。" "Base commands are missing and the current user has no sudo."
  fi
  say "==> 安装基础依赖" "==> installing base dependencies"
  case "$OS_FAMILY" in
    debian)
      $SUDO apt-get update
      $SUDO apt-get install -y ca-certificates curl tar coreutils python3 iproute2 gnupg
      ;;
    rhel)
      local dnf_cmd=dnf py
      command -v dnf >/dev/null 2>&1 || dnf_cmd=yum
      $SUDO "$dnf_cmd" install -y ca-certificates curl tar coreutils iproute \
        || die "无法安装基础依赖。" "Could not install base dependencies."
      if ! command -v python3 >/dev/null 2>&1; then
        $SUDO "$dnf_cmd" install -y python3 \
          || $SUDO "$dnf_cmd" install -y python36 \
          || $SUDO "$dnf_cmd" install -y python3.11 \
          || true
      fi
      if ! command -v python3 >/dev/null 2>&1; then
        py=$(command -v python3.6 || command -v python3.11 || command -v python3.9 || true)
        if [[ -n "$py" ]]; then
          $SUDO mkdir -p /usr/local/bin
          $SUDO ln -sf "$py" /usr/local/bin/python3
        fi
      fi
      ;;
    suse)
      $SUDO zypper --non-interactive install ca-certificates curl tar coreutils python3 iproute2
      ;;
    alpine)
      $SUDO apk add --no-cache ca-certificates curl tar coreutils python3 iproute2
      ;;
    arch)
      $SUDO pacman -Sy --needed --noconfirm ca-certificates curl tar coreutils python iproute2
      if ! command -v python3 >/dev/null 2>&1 && command -v python >/dev/null 2>&1; then
        $SUDO mkdir -p /usr/local/bin
        $SUDO ln -sf "$(command -v python)" /usr/local/bin/python3
      fi
      ;;
    *)
      die "缺少基础命令：$tool。请安装 curl、tar、coreutils、python3、iproute2。" "Missing base commands. Install curl, tar, coreutils, python3 and iproute2."
      ;;
  esac
  for tool in curl tar sha256sum python3 ss; do
    command -v "$tool" >/dev/null 2>&1 || die "缺少命令：$tool。请先手动安装。" "Missing command: $tool. Install it first."
  done
}

ensure_compose_plugin() {
  if docker compose version >/dev/null 2>&1; then return 0; fi
  local compose_arch compose_version base tmp asset docker_major
  case "$ARCH" in
    x86_64) compose_arch=x86_64 ;;
    aarch64) compose_arch=aarch64 ;;
    *) return 1 ;;
  esac
  docker_major=$(docker version --format '{{.Server.Version}}' 2>/dev/null | cut -d. -f1 || true)
  if [[ -n "${EASHELL_COMPOSE_VERSION:-}" ]]; then
    compose_version="$EASHELL_COMPOSE_VERSION"
  elif [[ "$docker_major" =~ ^[0-9]+$ ]] && ((docker_major < 28)); then
    # Compose 2.40 is the compatibility line for older Docker engines.
    compose_version=2.40.3
  else
    compose_version=latest
  fi
  if [[ "$compose_version" == latest ]]; then
    base="https://github.com/docker/compose/releases/latest/download"
  else
    base="https://github.com/docker/compose/releases/download/v${compose_version#v}"
  fi
  say "==> 安装 Docker Compose 插件（$compose_version）" "==> installing the Docker Compose plugin ($compose_version)"
  tmp=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-compose.XXXXXX") || return 1
  asset="docker-compose-linux-$compose_arch"
  say "    正在下载 Compose 插件..." "    downloading the Compose plugin..."
  if ! run_with_progress "下载 Compose 插件" "downloading the Compose plugin" \
      curl -fsSL "$base/$asset" -o "$tmp/$asset"; then
    rm -rf "$tmp"; return 1
  fi
  if ! curl -fsSL "$base/$asset.sha256" -o "$tmp/$asset.sha256"; then rm -rf "$tmp"; return 1; fi
  if ! (cd "$tmp" && sha256sum -c "$asset.sha256"); then rm -rf "$tmp"; return 1; fi
  $SUDO mkdir -p /usr/local/lib/docker/cli-plugins
  $SUDO install -m 0755 "$tmp/$asset" /usr/local/lib/docker/cli-plugins/docker-compose
  rm -rf "$tmp"
  docker compose version >/dev/null 2>&1
}

start_docker_service() {
  case "$INIT_SYSTEM" in
    systemd)
      $SUDO systemctl enable --now docker >/dev/null 2>&1 || $SUDO systemctl start docker >/dev/null 2>&1 || true ;;
    openrc)
      $SUDO rc-update add docker default >/dev/null 2>&1 || true
      $SUDO service docker start >/dev/null 2>&1 || true ;;
    sysv)
      $SUDO service docker start >/dev/null 2>&1 || true ;;
    *) : ;;
  esac
}

wait_docker_ready() {
  local i
  for ((i = 0; i < 30; i++)); do
    docker info >/dev/null 2>&1 && return 0
    sleep 1
  done
  return 1
}

# Package-manager calls can sit silently on a lock or a slow mirror. Keep the
# command attached to the terminal, but print an elapsed-time heartbeat.
run_with_progress() {
  local zh="$1" en="$2"; shift 2
  if [[ ! -t 1 ]]; then
    "$@"
    return $?
  fi
  local start=$SECONDS pid elapsed=0 hinted=0
  if [[ -t 0 ]]; then
    "$@" &
  else
    "$@" </dev/null &
  fi
  pid=$!
  while kill -0 "$pid" 2>/dev/null; do
    sleep 1
    elapsed=$((SECONDS - start))
    if ((elapsed > 0 && elapsed % 15 == 0)); then
      say "    ... $zh 仍在进行（${elapsed}s）" "    ... $en still running (${elapsed}s)"
    fi
    if ((elapsed >= 60 && hinted == 0)); then
      say "    提示：如果长时间没有输出，可能是在等待 apt/dpkg 锁或软件源网络。" \
          "    Hint: if this stalls, it may be waiting for an apt/dpkg lock or the package mirror."
      hinted=1
    fi
  done
  wait "$pid"
}

install_docker_debian() {
  local base=debian codename="$OS_CODENAME"
  case "$OS_ID" in
    ubuntu|linuxmint|pop|elementary|neon|zorin) base=ubuntu ;;
    debian|raspbian|devuan|mx) base=debian ;;
  esac
  if [[ "$OS_ID" != kali && -n "$codename" ]] \
      && [[ "$base" != ubuntu || "$OS_ID" == ubuntu || -n "$OS_UBUNTU_CODENAME" ]]; then
    say "    正在更新 apt 软件源..." "    updating apt package metadata..."
    run_with_progress "更新 apt 软件源" "updating apt package metadata" $SUDO apt-get update || true
    run_with_progress "安装 Docker 源依赖" "installing Docker repository prerequisites" \
      $SUDO apt-get install -y ca-certificates curl gnupg || true
    $SUDO install -m 0755 -d /etc/apt/keyrings
    if curl -fsSL "https://download.docker.com/linux/$base/gpg" -o /tmp/easyshell-docker.asc \
        && $SUDO install -m 0644 /tmp/easyshell-docker.asc /etc/apt/keyrings/docker.asc; then
      echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/$base $codename stable" \
        | $SUDO tee /etc/apt/sources.list.d/docker.list >/dev/null
      say "    正在刷新 Docker apt 源..." "    refreshing the Docker apt source..."
      if ! run_with_progress "刷新 Docker apt 源" "refreshing the Docker apt source" $SUDO apt-get update; then
        $SUDO rm -f /etc/apt/sources.list.d/docker.list
      else
        say "    正在下载并安装 Docker CE（apt 会显示下载进度）..." \
            "    downloading and installing Docker CE (apt shows download progress)..."
        if run_with_progress "安装 Docker CE" "installing Docker CE" \
            $SUDO apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin; then
          return 0
        fi
        if run_with_progress "安装 Docker CE（不含 Compose 插件）" "installing Docker CE without the Compose plugin" \
            $SUDO apt-get install -y docker-ce docker-ce-cli containerd.io; then
          return 0
        fi
      fi
    fi
  fi
  say "==> Docker 官方 apt 源不可用，尝试 get.docker.com" "==> official apt repo unavailable; trying get.docker.com"
  if run_with_progress "下载 get.docker.com 安装脚本" "downloading the get.docker.com installer" \
      curl -fsSL https://get.docker.com -o /tmp/easyshell-get-docker.sh \
      && run_with_progress "运行 get.docker.com 安装脚本" "running the get.docker.com installer" \
        $SUDO sh /tmp/easyshell-get-docker.sh; then
    return 0
  fi
  say "==> 尝试发行版自带的 Docker 包" "==> trying the distribution Docker packages"
  run_with_progress "更新发行版软件源" "updating distribution package metadata" $SUDO apt-get update || true
  run_with_progress "安装发行版 Docker 包" "installing distribution Docker packages" \
      $SUDO apt-get install -y docker.io docker-compose-v2 \
    || run_with_progress "安装发行版 Docker 包（备用）" "installing distribution Docker packages (fallback)" \
      $SUDO apt-get install -y docker.io docker-compose \
    || run_with_progress "安装发行版 Docker 包（仅 Docker）" "installing distribution Docker (Docker only)" \
      $SUDO apt-get install -y docker.io \
    || return 1
}

install_docker_rhel() {
  local dnf_cmd=dnf repo=
  command -v dnf >/dev/null 2>&1 || dnf_cmd=yum
  case "$OS_ID" in
    fedora) repo=https://download.docker.com/linux/fedora/docker-ce.repo ;;
    amzn) repo= ;;
    *) repo=https://download.docker.com/linux/centos/docker-ce.repo ;;
  esac
  if [[ -n "$repo" ]]; then
    # Write the repository file directly. This works with yum, dnf and dnf5,
    # whose config-manager syntax differs.
    if curl -fsSL "$repo" -o /tmp/easyshell-docker.repo; then
      $SUDO mkdir -p /etc/yum.repos.d
      $SUDO install -m 0644 /tmp/easyshell-docker.repo /etc/yum.repos.d/docker-ce.repo
      say "    正在刷新 Docker 软件源..." "    refreshing the Docker package metadata..."
      run_with_progress "刷新 Docker 软件源" "refreshing the Docker package metadata" \
        $SUDO "$dnf_cmd" makecache -y || true
    fi
    say "    正在下载并安装 Docker CE..." "    downloading and installing Docker CE..."
    if run_with_progress "安装 Docker CE" "installing Docker CE" \
        $SUDO "$dnf_cmd" install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin; then
      return 0
    fi
    if run_with_progress "安装 Docker CE（不含 Compose 插件）" "installing Docker CE without the Compose plugin" \
        $SUDO "$dnf_cmd" install -y docker-ce docker-ce-cli containerd.io; then
      return 0
    fi
  fi
  say "==> Docker 官方仓库不可用，尝试发行版 Docker 包" "==> official Docker repo unavailable; trying distribution packages"
  case "$OS_ID" in
    fedora)
      run_with_progress "安装 moby-engine" "installing moby-engine" \
        $SUDO dnf install -y moby-engine docker-compose \
        || run_with_progress "安装 moby-engine（不含 Compose）" "installing moby-engine without Compose" \
          $SUDO dnf install -y moby-engine || true ;;
    amzn)
      run_with_progress "安装发行版 Docker" "installing the distribution Docker package" \
        $SUDO "$dnf_cmd" install -y docker || true
      run_with_progress "安装发行版 Docker Compose" "installing the distribution Docker Compose package" \
        $SUDO "$dnf_cmd" install -y docker-compose || true ;;
    *)
      run_with_progress "安装发行版 Docker" "installing the distribution Docker package" \
        $SUDO "$dnf_cmd" install -y docker || true ;;
  esac
  if command -v docker >/dev/null 2>&1; then return 0; fi
  say "==> 尝试 get.docker.com" "==> trying get.docker.com"
  if run_with_progress "下载 get.docker.com 安装脚本" "downloading the get.docker.com installer" \
      curl -fsSL https://get.docker.com -o /tmp/easyshell-get-docker.sh \
      && run_with_progress "运行 get.docker.com 安装脚本" "running the get.docker.com installer" \
        $SUDO sh /tmp/easyshell-get-docker.sh; then
    return 0
  fi
  return 1
}

install_docker_suse() {
  run_with_progress "安装 Docker（zypper）" "installing Docker via zypper" \
    $SUDO zypper --non-interactive install docker docker-compose && return 0
  run_with_progress "安装 Docker（zypper，不含 Compose）" "installing Docker via zypper without Compose" \
    $SUDO zypper --non-interactive install docker && return 0
  if command -v SUSEConnect >/dev/null 2>&1; then
    say "SLES 可能需要先启用 containers 模块：SUSEConnect -p containers/..." \
        "SLES may need the containers module: SUSEConnect -p containers/..." >&2
  fi
  if run_with_progress "下载 get.docker.com 安装脚本" "downloading the get.docker.com installer" \
      curl -fsSL https://get.docker.com -o /tmp/easyshell-get-docker.sh \
      && run_with_progress "运行 get.docker.com 安装脚本" "running the get.docker.com installer" \
        $SUDO sh /tmp/easyshell-get-docker.sh; then
    return 0
  fi
  return 1
}

install_docker_alpine() {
  run_with_progress "安装 Docker（apk）" "installing Docker via apk" \
    $SUDO apk add --no-cache docker || return 1
  run_with_progress "安装 Docker Compose（apk）" "installing Docker Compose via apk" \
    $SUDO apk add --no-cache docker-cli-compose || true
}

install_docker_arch() {
  run_with_progress "安装 Docker（pacman）" "installing Docker via pacman" \
    $SUDO pacman -S --needed --noconfirm docker docker-compose && return 0
  run_with_progress "刷新软件源并安装 Docker（pacman）" "refreshing packages and installing Docker via pacman" \
    $SUDO pacman -Sy --needed --noconfirm docker docker-compose && return 0
  run_with_progress "安装 Docker（pacman，不含 Compose）" "installing Docker via pacman without Compose" \
    $SUDO pacman -S --needed --noconfirm docker && return 0
  return 1
}

install_docker() {
  if command -v docker >/dev/null 2>&1; then
    if docker compose version >/dev/null 2>&1; then
      if ((INSTALL_DOCKER)) && ! docker info >/dev/null 2>&1; then
        start_docker_service
        wait_docker_ready || true
      fi
      return 0
    fi
    if ((INSTALL_DOCKER)); then
      if ((DRY_RUN)); then
        say "dry-run：Docker 已存在，将安装 Compose 插件。" "dry-run: Docker exists; would install the Compose plugin."
        return 0
      fi
      if [[ ${EUID:-$(id -u)} -ne 0 && -z "$SUDO" ]]; then
        die "安装 Compose 插件需要 root 或 sudo。" "Installing the Compose plugin requires root or sudo."
      fi
      say "==> 启动 Docker 服务" "==> starting the Docker service"
      start_docker_service
      wait_docker_ready || die "Docker daemon 未启动。" "The Docker daemon did not start."
      ensure_compose_plugin || die "Docker Compose v2 安装失败。" "Docker Compose v2 installation failed."
      return 0
    fi
    return 0
  fi
  ((INSTALL_DOCKER)) || return 0
  if ((DRY_RUN)); then
    say "dry-run：将通过 $(docker_install_plan) 安装 Docker Engine 和 Compose。" \
        "dry-run: would install Docker Engine and Compose via $(docker_install_plan)."
    return 0
  fi
  if [[ ${EUID:-$(id -u)} -ne 0 && -z "$SUDO" ]]; then
    die "安装 Docker 需要 root 或 sudo。" "Installing Docker requires root or sudo."
  fi
  say "==> 安装 Docker Engine 和 Compose 插件（$(docker_install_plan)）" \
      "==> installing Docker Engine and the Compose plugin ($(docker_install_plan))"
  case "$OS_FAMILY" in
    debian) install_docker_debian || true ;;
    rhel) install_docker_rhel || true ;;
    suse) install_docker_suse || true ;;
    alpine) install_docker_alpine || true ;;
    arch) install_docker_arch || true ;;
    *) die "不支持自动安装 Docker 的发行版：$OS_ID。请预装 Docker 24+ 和 Compose v2.20+。" "Docker auto-install is unsupported on $OS_ID. Install Docker 24+ and Compose v2.20+ first." ;;
  esac
  if ! command -v docker >/dev/null 2>&1; then
    die "Docker 安装失败。请检查网络/软件源，或手动安装 Docker Engine 24+ 和 Compose v2.20+。" \
        "Docker installation failed. Check network/package sources, or install Docker Engine 24+ and Compose v2.20+ manually."
  fi
  say "==> 启动 Docker 服务" "==> starting the Docker service"
  start_docker_service
  wait_docker_ready || die "Docker daemon 未启动；请检查 systemctl status docker / service docker status。" "The Docker daemon did not start; check systemctl status docker or service docker status."
  if ! ensure_compose_plugin; then
    die "Docker Compose v2 安装失败。请安装 docker-compose-plugin 或设置 EASHELL_COMPOSE_VERSION。" \
        "Docker Compose v2 installation failed. Install docker-compose-plugin or set EASHELL_COMPOSE_VERSION."
  fi
  docker compose version >/dev/null 2>&1 || die "Docker Compose v2 不可用。" "Docker Compose v2 is unavailable."
}


check_docker() {
  if ! command -v docker >/dev/null; then
    if ((DRY_RUN)); then
      if ((INSTALL_DOCKER)); then
        say "dry-run：Docker 缺失，计划通过 --install-docker 安装。" "dry-run: Docker is missing; --install-docker would install it."
      else
        say "dry-run：Docker 缺失；实际安装会失败，除非加 --install-docker。" "dry-run: Docker is missing; a real install would fail unless --install-docker is used."
      fi
      return 0
    fi
    die "需要 Docker Engine 24+；可使用 --install-docker。" "Docker Engine 24+ is required; use --install-docker."
  fi
  docker info >/dev/null 2>&1 || die "Docker daemon 不可用或当前用户无权限。" "Docker daemon is unavailable or permission is denied."
  docker compose version >/dev/null 2>&1 || die "需要 Docker Compose v2.20+。" "Docker Compose v2.20+ is required."
  local path; path="$(command -v docker)"
  [[ "$path" == /snap/* ]] && die "不支持 Snap Docker，请安装官方 Docker CE。" "Snap Docker is unsupported; install Docker CE."
  if docker info -f '{{json .SecurityOptions}}' 2>/dev/null | grep -q rootless; then
    die "不支持 rootless Docker 用于本发布。" "Rootless Docker is unsupported for this release."
  fi
  local docker_version docker_major compose_version compose_major compose_minor
  docker_version=$(docker version --format '{{.Server.Version}}' 2>/dev/null || true)
  docker_major=${docker_version%%.*}
  if [[ "$docker_major" =~ ^[0-9]+$ ]] && ((docker_major < 24)); then
    say "警告：Docker $docker_version 低于 24，超出测试矩阵；建议升级 Docker。" \
        "Warning: Docker $docker_version is below 24 and outside the tested matrix; upgrade Docker if possible."
  fi
  compose_version=$(docker compose version 2>/dev/null | grep -oE 'v?[0-9]+\.[0-9]+' | head -1 | tr -d v || true)
  compose_major=${compose_version%%.*}
  compose_minor=${compose_version#*.}
  if [[ ! "$compose_major" =~ ^[0-9]+$ || ! "$compose_minor" =~ ^[0-9]+$ ]] \
      || (( compose_major < 2 || (compose_major == 2 && compose_minor < 20) )); then
    say "警告：Compose 版本低于 2.20，继续但可能不满足支持矩阵。" \
        "Warning: Compose is below 2.20; continuing but outside the tested matrix."
  fi
}

env_get() {
  grep -E "^$1=" "$ROOT/.env" 2>/dev/null | tail -1 | cut -d= -f2- \
    | sed -E 's/[[:space:]]+#.*$//; s/[[:space:]]+$//' || true
}

port_only() { printf '%s' "${1##*:}"; }
wait_remaining() { local left=$(( $1 - SECONDS )); ((left > 0)) && printf '%s' "$left" || printf '1'; }

project_name() {
  if [[ -n "$PROJECT" ]]; then printf '%s' "$PROJECT"; return; fi
  local p
  p=$(env_get COMPOSE_PROJECT_NAME)
  [[ -n "$p" ]] || p=$(basename "$ROOT" | tr '[:upper:]' '[:lower:]' | tr -cd 'a-z0-9_-')
  printf '%s' "$p"
}

project_from_labels() {
  local p
  p=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' easyshell-server 2>/dev/null || true)
  if [[ -n "$p" && "$p" != "<no value>" ]]; then printf '%s' "$p"; return 0; fi
  return 1
}

active_compose_files() {
  local raw file printed=0
  if [[ -f "$ROOT/.easyshell-instance.json" && -f "$ROOT/.easyshell-ownership.json" ]]; then
    printf '%s\n' "$ROOT/$COMPOSE_FILE" "$ROOT/.easyshell-instance.json"
    return 0
  fi
  if [[ -f "$ROOT/.easyshell-legacy-update.json" ]]; then
    printf '%s\n' "$ROOT/docker-compose.yml"
    return 0
  fi
  raw=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.config_files"}}' easyshell-server 2>/dev/null || true)
  if [[ -n "$raw" && "$raw" != "<no value>" ]]; then
    IFS=',' read -ra files <<< "$raw"
    for file in "${files[@]}"; do
      # A previous update may have recorded its temporary image override here.
      # That file is removed on success, so never pass a stale path to Compose.
      if [[ -n "$file" && -f "$file" ]]; then
        printf '%s\n' "$file"
        printed=1
      fi
    done
    ((printed)) && return 0
  fi
  printf '%s\n' "$ROOT/docker-compose.yml"
}

compose() {
  docker compose --project-name "$(project_name)" --project-directory "$ROOT" "${COMPOSE_FILES[@]}" "$@"
}

active_compose() {
  case "$ACTION" in
    start|restart|stop) compose "$@"; return ;;
  esac
  local -a args=()
  local file
  while IFS= read -r file; do
    [[ -n "$file" ]] && args+=(-f "$file")
  done < <(active_compose_files)
  docker compose --project-name "$(project_name)" --project-directory "$ROOT" "${args[@]}" "$@"
}

volume_exists() { docker volume inspect "$1" >/dev/null 2>&1; }

prepare_install() {
  local recovery=""
  if [[ -f "$ROOT/.easyshell-ownership.json" && ! -L "$ROOT/.easyshell-ownership.json" \
        && ! -L "$ROOT/install.sh" && -f "$ROOT/install.sh" ]] \
      && [[ "$(sha256sum < "$ROOT/install.sh" | cut -d' ' -f1)" == 45ab16867a0ccc1ae959722ceafd4463a43a4bf86da72765bfd68c287712b437 ]] \
      && python3 -I -c 'import json,sys; sys.exit(json.load(sys.stdin).get("phase") != "pending")' < "$ROOT/.easyshell-ownership.json"; then
    # Recover the two affected bundles without changing the selected application version.
    recovery=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-resume.XXXXXX")
    ( PRODUCT_VERSION=2.0.9; download_bundle_to "$recovery" ) || {
      rm -rf -- "$recovery"
      die "无法下载修复后的安装包。" "Cannot download the corrected installer."
    }
  fi
  local rc=0
  EASHELL_RESUME_BUNDLE="$recovery" instance_resources prepare "$(cli_target)" || rc=$?
  if [[ -n "$recovery" ]]; then rm -rf -- "$recovery"; fi
  (( rc == 0 )) || die "无法核实项目归属，拒绝安装。" \
    "Cannot verify project ownership; refusing installation. For a legacy installation use the guarded update path."
  if [[ -n "$recovery" ]]; then
    PRODUCT_VERSION=$(env_get EASHELL_VERSION)
    validate_product_version
    export EASHELL_VERSION="$PRODUCT_VERSION"
  fi
  COMPOSE_FILES=(-f "$ROOT/$COMPOSE_FILE" -f "$ROOT/.easyshell-instance.json")
}

cli_target() {
  local target="${EASHELL_CLI_TARGET:-}"
  if [[ -z "$target" ]]; then
    if [[ ${EUID:-$(id -u)} -eq 0 || -n "$SUDO" ]]; then
      target=/usr/local/bin/easyshell
    else
      target="$HOME/.local/bin/easyshell"
    fi
  fi
  printf '%s' "$target"
}

install_cli() {
  local target staged source="$ROOT/scripts/easyshell-cli.sh"
  local -a elevate=()
  target=$(cli_target)
  [[ -f "$source" && ! -L "$source" && ! -L "$target" && ! -d "$target" ]] || return 1
  [[ "$target" == /* && "$(realpath -m -- "$target")" == "$target" ]] || return 1
  if [[ -e "$target" ]]; then
    # A previous command may have been replaced, or may serve another root.
    python3 -I - "$ROOT" "$target" <<'PY' || return 1
import hashlib, json, sys
from pathlib import Path
root, target = map(Path, sys.argv[1:])
receipt = root / '.easyshell-ownership.json'
if receipt.resolve() != receipt or not receipt.is_file() or not target.is_file():
    sys.exit(1)
saved = json.loads(receipt.read_text())
st = target.stat()
stamp = [st.st_dev, st.st_ino, hashlib.sha256(target.read_bytes()).hexdigest()]
if (saved.get('directory') != str(root.resolve()) or saved.get('cli') != str(target)
        or st.st_nlink != 1 or saved.get('command') != stamp):
    sys.exit(1)
PY
    cmp -s -- "$source" "$target" && return 0
  fi
  if [[ "$target" == /usr/local/bin/* ]]; then
    if [[ -n "$SUDO" ]]; then elevate=("$SUDO"); fi
  else
    mkdir -p "$(dirname "$target")" || return 1
  fi
  if [[ ! -e "$target" && -f "$ROOT/.easyshell-ownership.json" ]]; then
    # Bind the inode before publishing it. A crash after rename leaves a
    # verifiable command without granting a pending installation delete rights.
    staged=$("${elevate[@]}" mktemp "$target.XXXXXXXX") || return 1
    if ! "${elevate[@]}" install -m 0755 "$source" "$staged" \
        || ! instance_resources stage "$target" "$staged" \
        || ! "${elevate[@]}" mv -nT -- "$staged" "$target" || [[ -e "$staged" ]]; then
      "${elevate[@]}" rm -f -- "$staged"
      return 1
    fi
    return 0
  fi
  "${elevate[@]}" install -m 0755 "$source" "$target"
}

record_instance() {
  local installed_cli=""
  if [[ -L "$STATE_FILE" || -L "$SYSTEM_STATE_FILE" || -L "$ROOT/.easyshell-installed" \
      || "$(realpath -m -- "$STATE_FILE")" != "$STATE_FILE" || "$(realpath -m -- "$SYSTEM_STATE_FILE")" != "$SYSTEM_STATE_FILE" ]] \
      || { [[ -e "$STATE_FILE" ]] && ! printf '%s\n' "$ROOT" | cmp -s - "$STATE_FILE"; } \
      || { [[ -e "$SYSTEM_STATE_FILE" ]] && ! printf '%s\n' "$ROOT" | $SUDO cmp -s - "$SYSTEM_STATE_FILE"; }; then
    say "安装记录存在冲突，保留原命令和记录。" "Conflicting installation records; retaining the existing command and records."
    return 1
  fi
  mkdir -p "$STATE_DIR"
  printf '%s\n' "$ROOT" > "$STATE_FILE"
  chmod 600 "$STATE_FILE"
  if [[ -z "${EASHELL_CLI_TARGET:-}" && ( $EUID -eq 0 || -n "$SUDO" ) && ! -L "$SYSTEM_STATE_FILE" ]]; then
    $SUDO mkdir -p "$(dirname "$SYSTEM_STATE_FILE")" || return 1
    printf '%s\n' "$ROOT" | $SUDO tee "$SYSTEM_STATE_FILE" >/dev/null || return 1
    $SUDO chmod 600 "$SYSTEM_STATE_FILE" || return 1
  fi
  printf '%s\n' "${PRODUCT_VERSION:-installed}" > "$ROOT/.easyshell-installed"
  chmod 600 "$ROOT/.easyshell-installed"
  if install_cli; then
    installed_cli=$(cli_target)
  else
    say "警告：无法安装 easyshell 命令；请重新运行安装器。" "Warning: could not install the easyshell command; rerun the installer."
  fi
  if [[ -f "$ROOT/.easyshell-ownership.json" ]]; then
    instance_resources record "$installed_cli" "${1:-}" "${2:-}" || die "未能保存安装归属，请手动核对。" \
      "Installation incomplete: could not finalize ownership. Review the retained installation."
  else
    if [[ -n "${1:-}" ]]; then
      instance_resources legacy "$installed_cli" "$1" "$2" || die "无法核实升级配置。" "Cannot verify legacy upgrade configuration."
    fi
    say "旧安装缺少归属记录，卸载需手动核对。" "Legacy installation has no ownership receipt; automatic removal remains disabled."
  fi
}

docker_instance_dir() {
  command -v docker >/dev/null 2>&1 || return 1
  local container dir
  for container in easyshell-server easyshell-web; do
    dir=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container" 2>/dev/null || true)
    if [[ -n "$dir" && "$dir" != "<no value>" && -f "$dir/.env" ]]; then
      printf '%s' "$dir"
      return 0
    fi
  done
  return 1
}
container_exists() { docker inspect "$1" >/dev/null 2>&1; }
container_running() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null || true)" == "true" ]]; }
container_health() {
  docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$1" 2>/dev/null || true
}
image_of() { docker inspect -f '{{.Config.Image}}' "$1" 2>/dev/null || true; }
volume_mount() {
  docker inspect -f '{{range .Mounts}}{{if eq .Destination "'"$2"'"}}{{.Name}}{{end}}{{end}}' "$1" 2>/dev/null || true
}

port_in_use() {
  if command -v ss >/dev/null 2>&1; then
    ss -ltn 2>/dev/null
  elif command -v netstat >/dev/null 2>&1; then
    netstat -ltn 2>/dev/null
  else
    return 1
  fi | awk '{print $4}' | grep -Eq "[:.]${1}$"
}

check_ports() {
  local web server mysql redis
  web=$(env_get WEB_PORT); web=${web:-18880}
  server=$(env_get SERVER_PORT); server=${server:-18080}
  mysql=$(env_get MYSQL_PORT); mysql=${mysql:-13306}
  redis=$(env_get REDIS_PORT); redis=${redis:-16379}
  for pair in "WEB_PORT:$web" "SERVER_PORT:$server" "MYSQL_PORT:$mysql" "REDIS_PORT:$redis"; do
    local label=${pair%%:*} port
    port=$(port_only "${pair#*:}")
    if port_in_use "$port"; then
      if container_exists easyshell-server || container_exists easyshell-web || container_exists easyshell-mysql || container_exists easyshell-redis; then
        say "端口 $port（$label）已由现有 EasyShell 容器占用，更新时允许。" "Port $port ($label) is held by an existing EasyShell container; allowed for update."
      else
        die "端口 $port（$label）已被占用。" "Port $port ($label) is already in use."
      fi
    fi
  done
}

check_resources() {
  local free_kb mem_kb
  free_kb=$(df -Pk "$ROOT" | awk 'NR==2 {print $4}')
  (( free_kb >= 5 * 1024 * 1024 )) || die "安装目录可用空间不足 5GB。" "At least 5GB free space is required."
  # 2GB is the tested/recommended baseline, but small VPSes often run with
  # swap or a reduced JVM heap. Do not block the installation on RAM alone.
  mem_kb=$(awk '/MemTotal/ {print $2}' /proc/meminfo)
  if [[ "$mem_kb" =~ ^[0-9]+$ ]] && (( mem_kb < 2 * 1024 * 1024 )); then
    say "警告：检测到内存低于 2GB，服务可能因内存不足被终止；安装将继续。" \
        "Warning: less than 2GB RAM detected; services may be OOM-killed. Continuing."
  fi
}

ensure_env() {
  local env_created=0
  if [[ ! -f "$ROOT/.env" ]]; then
    [[ -f "$ROOT/.env.example" ]] || die "缺少 .env.example。" ".env.example is missing."
    cp "$ROOT/.env.example" "$ROOT/.env.tmp.$$"
    chmod 600 "$ROOT/.env.tmp.$$"
    if ! grep -q '^EASHELL_VERSION=' "$ROOT/.env.tmp.$$"; then
      printf '\nEASHELL_VERSION=%s\n' "$PRODUCT_VERSION" >> "$ROOT/.env.tmp.$$"
    fi
    env_created=1
  fi
  if ((env_created)); then
    mv -f "$ROOT/.env.tmp.$$" "$ROOT/.env"
  fi
}

adapt_resources_env() {
  local env="$ROOT/.env" cpus mem_kb low_mem=0 low_resource=0
  [[ -f "$env" ]] || return 0
  cpus=$(nproc 2>/dev/null || getconf _NPROCESSORS_ONLN 2>/dev/null || echo 1)
  [[ "$cpus" =~ ^[0-9]+$ ]] && ((cpus >= 1)) || cpus=1
  mem_kb=$(awk '/MemTotal/ {print $2}' /proc/meminfo 2>/dev/null || true)
  if [[ "$mem_kb" =~ ^[0-9]+$ ]] && ((mem_kb < 2 * 1024 * 1024)); then low_mem=1; fi
  if ((low_mem || cpus < 2)); then
    low_resource=1
    HEALTH_TIMEOUT=900
  else
    HEALTH_TIMEOUT=300
  fi
  # Never ask Docker for more CPUs than the host has: on a 1-CPU VPS a hard
  # limit of 2.0 makes `compose up` fail before the container can start.
  # On a small VPS also lower the JVM/sandbox footprint and widen the health
  # window; first boot can take several minutes on one core.
  python3 - "$env" "$cpus" "$low_mem" "$low_resource" <<'PY'
from pathlib import Path
import sys
path = Path(sys.argv[1])
limit = float(sys.argv[2])
low_mem = sys.argv[3] == "1"
low_resource = sys.argv[4] == "1"

cpu_defaults = {
    "EASYSHELL_CODE_CPUS": 2.0,
    "EASYSHELL_SERVER_CPUS": 2.0,
    "EASYSHELL_WEB_CPUS": 0.5,
}
health = {
    "EASYSHELL_SERVER_HEALTH_START": "600s",
    "EASYSHELL_SERVER_HEALTH_RETRIES": "12",
    "EASYSHELL_SANDBOX_HEALTH_START": "300s",
    "EASYSHELL_SANDBOX_HEALTH_RETRIES": "10",
}
low_mem_keys = {
    "JAVA_OPTS",
    "EASHELL_SERVER_MEMORY",
    "EASHELL_CODE_MEMORY",
    "EASHELL_CODE_CONCURRENCY",
    "EASHELL_CODE_QUEUE",
}

intercept = set(cpu_defaults)
if low_resource:
    intercept |= set(health)
if low_mem:
    intercept |= low_mem_keys

seen = {}
out = []
for line in path.read_text().splitlines():
    key = line.split("=", 1)[0].strip() if "=" in line and not line.lstrip().startswith("#") else ""
    if key in intercept:
        seen[key] = line.split("=", 1)[1].strip()
    else:
        out.append(line)

for key, default in cpu_defaults.items():
    try:
        value = float(seen.get(key, default))
    except ValueError:
        value = default
    value = min(max(value, 0.01), limit)
    out.append(f"{key}={value:g}")

if low_resource:
    for key, value in health.items():
        out.append(f"{key}={seen.get(key) or value}")

if low_mem:
    java = seen.get("JAVA_OPTS", "")
    if not java or "-Xmx1g" in java:
        java = "-Xms128m -Xmx512m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError"
    out.append(f"JAVA_OPTS={java}")
    out.append(f"EASHELL_SERVER_MEMORY={seen.get('EASHELL_SERVER_MEMORY', '1g') if seen.get('EASHELL_SERVER_MEMORY', '2g') != '2g' else '1g'}")
    out.append(f"EASHELL_CODE_MEMORY={seen.get('EASHELL_CODE_MEMORY', '1g') if seen.get('EASHELL_CODE_MEMORY', '2g') != '2g' else '1g'}")
    out.append(f"EASHELL_CODE_CONCURRENCY={seen.get('EASHELL_CODE_CONCURRENCY', '1') if seen.get('EASHELL_CODE_CONCURRENCY') not in (None, '', '2') else '1'}")
    out.append(f"EASHELL_CODE_QUEUE={seen.get('EASHELL_CODE_QUEUE', '4') if seen.get('EASHELL_CODE_QUEUE') not in (None, '', '8') else '4'}")

path.write_text("\n".join(out) + "\n")
PY
}

pin_env_version() {
  python3 - "$ROOT/.env" "$PRODUCT_VERSION" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]); v=sys.argv[2]
lines=p.read_text().splitlines()
out=[]
for line in lines:
    if line.startswith(('EASYSHELL_SERVER_IMAGE=','EASYSHELL_WEB_IMAGE=','EASYSHELL_CODE_SANDBOX_IMAGE=')):
        out.append('# upgraded-to-'+v+': '+line)
    elif line.startswith('EASHELL_VERSION='):
        out.append('EASHELL_VERSION='+v)
    else:
        out.append(line)
if not any(x.startswith('EASHELL_VERSION=') for x in out):
    out.append('EASHELL_VERSION='+v)
p.write_text('\n'.join(out)+'\n')
PY
}

wait_exited_ok() {
  local service="$1" timeout="${2:-120}" id status code elapsed=0
  while ((elapsed < timeout)); do
    id=$(compose ps --all --quiet "$service" 2>/dev/null || true)
    if [[ -n "$id" ]]; then
      status=$(docker inspect -f '{{.State.Status}}' "$id" 2>/dev/null || true)
      code=$(docker inspect -f '{{.State.ExitCode}}' "$id" 2>/dev/null || true)
      [[ "$status" == "exited" && "$code" == "0" ]] && return 0
      [[ "$status" == "exited" && "$code" != "0" ]] && return 1
    fi
    sleep 2; elapsed=$((elapsed + 2))
  done
  return 1
}

wait_health() {
  local service="$1" timeout="${2:-240}" id state elapsed=0
  say "==> 等待 $service 健康（最多 ${timeout}s）" "==> waiting for $service health (up to ${timeout}s)"
  while ((elapsed < timeout)); do
    id=$(compose ps -q "$service" 2>/dev/null || true)
    if [[ -n "$id" ]]; then
      state=$(container_health "$id")
      [[ "$state" == "healthy" || "$state" == "running" ]] && return 0
    fi
    if ((elapsed > 0 && elapsed % 30 == 0)); then
      say "    仍在等待 $service：${elapsed}s/${timeout}s（$state）" \
          "    still waiting for $service: ${elapsed}s/${timeout}s ($state)"
    fi
    sleep 2; elapsed=$((elapsed + 2))
  done
  return 1
}

server_health_up() {
  curl -q -fsS -m 3 -w '\n%{http_code}' "http://127.0.0.1:$1/actuator/health" 2>/dev/null | python3 -I -c '
import json, sys

def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError()
    return result

def invalid(_):
    raise ValueError()

try:
    body, code = sys.stdin.buffer.read().rsplit(b"\n", 1)
    data = json.loads(body.decode("utf-8"), object_pairs_hook=unique, parse_constant=invalid)
    sys.exit(0 if code == b"200" and isinstance(data, dict) and data.get("status") == "UP" else 1)
except (ValueError, RecursionError):
    sys.exit(1)
'
}

wait_all() {
  local web server web_port server_port
  web=$(grep -E '^WEB_PORT=' "$ROOT/.env" 2>/dev/null | tail -1 | cut -d= -f2- || true); web=${web:-18880}
  server=$(grep -E '^SERVER_PORT=' "$ROOT/.env" 2>/dev/null | tail -1 | cut -d= -f2- || true); server=${server:-18080}
  web_port=$(port_only "$web")
  server_port=$(port_only "$server")
  for service in easyshell-mysql easyshell-redis easyshell-code-sandbox easyshell-server easyshell-web; do
    wait_health "$service" "${HEALTH_TIMEOUT:-300}" || { compose ps; compose logs --tail=80 "$service" || true; return 1; }
  done
  for _ in $(seq 1 30); do
    server_health_up "$server_port" \
      && curl -q -fsS -m 3 -o /dev/null "http://127.0.0.1:${web_port}/" 2>/dev/null && return 0
    sleep 2
  done
  compose ps; return 1
}

start_fresh_stack() {
  local deadline
  [[ "$INSTALL_WAIT" =~ ^[0-9]+$ ]] && ((INSTALL_WAIT >= 60)) || INSTALL_WAIT=900
  deadline=$((SECONDS + INSTALL_WAIT))
  say "==> 启动 secrets 初始化" "==> starting the secrets initializer"
  compose up -d --no-deps --force-recreate easyshell-secrets || die "secrets 启动失败。" "secrets start failed."
  if ! wait_exited_ok easyshell-secrets 180; then
    compose logs --no-color --tail=120 easyshell-secrets || true
    die "secrets 初始化失败；请检查上面的日志。" "secrets initialization failed; inspect the logs above."
  fi
  say "==> 启动 MySQL 和 Redis" "==> starting MySQL and Redis"
  compose up -d --no-deps easyshell-mysql easyshell-redis || die "MySQL/Redis 启动失败。" "MySQL/Redis start failed."
  wait_health easyshell-mysql 300 || die "MySQL 未健康。" "MySQL did not become healthy."
  wait_health easyshell-redis 120 || die "Redis 未健康。" "Redis did not become healthy."
  if ! docker exec easyshell-mysql sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; mysql -uroot -Nse "SELECT 1"' >/dev/null 2>&1; then
    compose logs --no-color --tail=80 easyshell-mysql || true
    die "MySQL 数据卷与 db_root_secret 不匹配。请恢复原来的 db_root_secret 卷，或在确认无数据后删除 MySQL 数据卷重装。" \
        "MySQL data does not match db_root_secret. Restore the original db_root_secret volume, or remove the MySQL data volume only if you accept data loss."
  fi
  say "==> 初始化数据库账号" "==> initializing the database account"
  compose up -d --no-deps --force-recreate easyshell-db-user || die "数据库账号初始化失败。" "Database account initialization failed."
  if ! wait_exited_ok easyshell-db-user 180; then
    compose logs --no-color --tail=120 easyshell-db-user || true
    die "数据库账号初始化失败；请检查上面的日志。" "Database account initialization failed; inspect the logs above."
  fi
  say "==> 启动 Server 和 Web" "==> starting the Server and Web"
  compose up -d --no-deps easyshell-server easyshell-web || die "Server 或 Web 启动失败。" "Server or Web start failed."
  wait_health easyshell-server "$(wait_remaining "$deadline")" || die "Server 未在等待上限内健康；请检查 easyshell logs。" "Server did not become healthy within the wait limit; check easyshell logs."
  # Start the Sandbox after the Server is idle. Its startup policy probes run
  # short-lived JVMs; on one CPU they are much less likely to time out now.
  say "==> 启动 Sandbox（核心代码执行组件）" "==> starting the Sandbox (core code-execution component)"
  compose up -d --no-deps easyshell-code-sandbox || die "Sandbox 启动失败。" "Sandbox start failed."
  wait_health easyshell-code-sandbox "$(wait_remaining "$deadline")" || {
    compose logs --no-color --tail=120 easyshell-code-sandbox || true
    die "Sandbox 未在等待上限内健康；安装未完成。如果刚更新安装器，请运行 easyshell update 拉取新的同标签镜像。" \
        "Sandbox did not become healthy within the wait limit; installation is incomplete. If the installer was just updated, run easyshell update to pull the refreshed same-tag image."
  }
  wait_health easyshell-web "$(wait_remaining "$deadline")" || die "Web 未在等待上限内健康。" "Web did not become healthy within the wait limit."
}

start_existing_stack() {
  local deadline
  [[ "$INSTALL_WAIT" =~ ^[0-9]+$ ]] && ((INSTALL_WAIT >= 60)) || INSTALL_WAIT=900
  deadline=$((SECONDS + INSTALL_WAIT))
  active_compose up -d --no-deps --force-recreate easyshell-secrets || die "secrets 启动失败。" "secrets start failed."
  wait_exited_ok easyshell-secrets 180 || die "secrets 初始化失败。" "secrets initialization failed."
  active_compose up -d --no-deps easyshell-mysql easyshell-redis || die "MySQL/Redis 启动失败。" "MySQL/Redis start failed."
  wait_health easyshell-mysql 300 || die "MySQL 未健康。" "MySQL did not become healthy."
  wait_health easyshell-redis 120 || die "Redis 未健康。" "Redis did not become healthy."
  active_compose up -d --no-deps --force-recreate easyshell-db-user || die "数据库账号初始化失败。" "Database account initialization failed."
  wait_exited_ok easyshell-db-user 180 || { active_compose logs --no-color --tail=80 easyshell-db-user || true; die "数据库账号初始化失败。" "Database account initialization failed."; }
  active_compose up -d --no-deps easyshell-server easyshell-web || die "Server 或 Web 启动失败。" "Server or Web start failed."
  wait_health easyshell-server "$(wait_remaining "$deadline")" || { active_compose logs --no-color --tail=100 easyshell-server || true; die "Server 未在等待上限内健康。" "Server did not become healthy within the wait limit."; }
  # Recreate the Sandbox so a stale unhealthy health state and old container
  # configuration cannot survive a plain start/restart. Its journal lives in a volume.
  active_compose up -d --no-deps --force-recreate easyshell-code-sandbox || die "Sandbox 启动失败。" "Sandbox start failed."
  wait_health easyshell-code-sandbox "$(wait_remaining "$deadline")" || {
    active_compose logs --no-color --tail=120 easyshell-code-sandbox || true
    die "Sandbox 未在等待上限内健康；核心代码执行功能不可用。如果刚更新安装器，请运行 easyshell update 拉取新的同标签镜像（start 不会自动拉取）。" \
        "Sandbox did not become healthy within the wait limit; core code execution is unavailable. If the installer was just updated, run easyshell update to pull the refreshed same-tag image (start does not pull)."
  }
  wait_health easyshell-web "$(wait_remaining "$deadline")" || die "Web 未在等待上限内健康。" "Web did not become healthy within the wait limit."
}

cleanup_failed_install() {
  local rc=$?
  trap - EXIT
  if ((rc != 0)); then
    say "安装未完成；保留现有资源以便继续安装。" "Installation did not complete; retaining resources for a retry."
    compose ps 2>/dev/null || true
    for service in easyshell-secrets easyshell-db-user easyshell-server; do
      compose logs --no-color --tail=100 "$service" 2>/dev/null || true
    done
  fi
  exit "$rc"
}

fresh_install() {
  [[ -f "$ROOT/docker-compose.yml" ]] || die "缺少 docker-compose.yml。" "docker-compose.yml is missing."
  if [[ -f "$ROOT/.easyshell-installed" ]]; then
    say "==> EasyShell 已安装；检查并启动现有服务（不会重置数据）" \
        "==> EasyShell is installed; checking and starting the existing stack (data is not reset)"
  elif [[ -f "$ROOT/.env" ]] \
      || container_exists easyshell-server || container_exists easyshell-mysql || container_exists easyshell-web \
      || volume_exists "$(project_name)_easyshell_secrets"; then
    say "==> 检测到未完成的安装；继续执行（保留现有数据卷）" \
        "==> interrupted installation detected; resuming (existing volumes are preserved)"
  fi
  check_ports
  check_resources
  if ((DRY_RUN)); then
    say_plan
    if ((BUILD)); then
      say "dry-run：将构建镜像并启动全部服务。" "dry-run: would build images and start all services."
    else
      say "dry-run：将使用/生成 .env、拉取镜像并启动全部服务。" "dry-run: would use/create .env, pull images and start all services."
    fi
    return 0
  fi
  prepare_install
  ensure_env
  adapt_resources_env
  local install_version="$PRODUCT_VERSION" env_version
  if [[ -f "$ROOT/.env" ]]; then
    env_version=$(env_get EASHELL_VERSION)
    [[ -n "$env_version" ]] && install_version="${env_version#v}"
  fi
  export EASYSHELL_SERVER_IMAGE="laolupaojiao/easyshell-server:$install_version"
  export EASYSHELL_WEB_IMAGE="laolupaojiao/easyshell-web:$install_version"
  export EASYSHELL_CODE_SANDBOX_IMAGE="laolupaojiao/easyshell-code-sandbox:$install_version"
  trap cleanup_failed_install EXIT
  say "==> 校验 Compose 配置" "==> validating Compose configuration"
  compose config --quiet
  if ((BUILD)); then
    say "==> 从源码构建 $PRODUCT_VERSION 镜像" "==> building $PRODUCT_VERSION images from source"
    compose build
  else
    say "==> 拉取固定版本镜像 $PRODUCT_VERSION" "==> pulling fixed image version $PRODUCT_VERSION"
    compose pull
  fi
  # Pull/build can be long: repeat the inventory immediately before recreation.
  prepare_install
  say "==> 启动 EasyShell" "==> starting EasyShell"
  start_fresh_stack
  trap - EXIT
  record_instance
  print_ready
}

print_ready() {
  local web server web_host web_port health headline
  web=$(env_get WEB_PORT); web=${web:-18880}
  server=$(env_get SERVER_PORT); server=${server:-18080}
  web_host=${web%:*}; web_port=${web##*:}
  if [[ "$web" != *:* ]]; then web_host=localhost; web_port=$web; fi
  [[ "$web_host" == 0.0.0.0 || "$web_host" == "::" || -z "$web_host" ]] && web_host=localhost
  health=$(container_health easyshell-server 2>/dev/null || true)
  if [[ "$health" == "healthy" ]]; then
    headline="EasyShell is up."
  else
    headline="EasyShell is starting. First boot can take a few minutes on a small VPS."
  fi
  cat <<TXT

${headline}

  URL:            http://${web_host}:${web_port}
  Setup:          http://${web_host}:${web_port}/setup
  Status:         ${health:-unknown}
  Health:         http://127.0.0.1:${server}/actuator/health
  CLI:            easyshell --help
  URL command:    easyshell url
  Logs:           easyshell logs
  Stop:           easyshell stop
  Remove:         easyshell uninstall

Next steps / 下一步:

  1. Open / 打开:  http://${web_host}:${web_port}/setup

  2. Get the one-time setup token / 获取一次性 setup token:
       easyshell token

     If the command is unavailable / 如果命令不可用:
       docker exec easyshell-server cat /secrets/setup_token

  3. Create the first admin account / 创建第一个管理员账号:
       no default username or password / 没有默认用户名和密码
       enter your own username and password on /setup / 在 /setup 自行设置
TXT
}

# ---------- 1.1.2 upgrade ----------

sql_exec() {
  local container="$1" database="$2" sql="$3"
  docker exec "$container" sh -ec \
    'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --database "$1" -Nse "$2"' \
    sh "$database" "$sql"
}

mysql_checksums() {
  local container="$1" database="$2" out="$3" table sum rows
  : > "$out"
  local tables
  tables=$(sql_exec "$container" "$database" \
    "SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE' ORDER BY table_name") \
    || return 1
  [[ -n "$tables" ]] || return 1
  while IFS= read -r table; do
    [[ "$table" =~ ^[A-Za-z0-9_]+$ ]] || return 1
    sum=$(sql_exec "$container" "$database" "CHECKSUM TABLE \`$table\`" | awk -F'\t' '{print $2}') || return 1
    [[ -n "$sum" && "$sum" != "NULL" ]] || return 1
    rows=$(sql_exec "$container" "$database" "SELECT COUNT(*) FROM \`$table\`") || return 1
    [[ "$rows" =~ ^[0-9]+$ ]] || return 1
    printf '%s\t%s\t%s\n' "$table" "$sum" "$rows" >> "$out"
  done <<< "$tables"
  [[ -s "$out" ]]
}

mysql_check_tables() {
  local container="$1" database="$2" table tables
  tables=$(sql_exec "$container" "$database" \
    "SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE() AND table_type='BASE TABLE' ORDER BY table_name") \
    || return 1
  while IFS= read -r table; do
    [[ "$table" =~ ^[A-Za-z0-9_]+$ ]] || return 1
    # MySQL prints CHECK TABLE columns tab-separated (table, op, status, OK);
    # match the status field regardless of tab or space padding.
    sql_exec "$container" "$database" "CHECK TABLE \`$table\`" | grep -qiE '[[:space:]]OK[[:space:]]*$' || return 1
  done <<< "$tables"
}

archive_volume() {
  local volume="$1" file="$2" image="$3"
  [[ -n "$volume" ]] || return 1
  docker run --rm --pull never --network none --read-only --user 0 --entrypoint tar \
    --mount "type=volume,src=$volume,dst=/data,readonly" "$image" -C /data -cf - . > "$file" \
    || return 1
  tar -tf "$file" >/dev/null || return 1
}

restore_volume() {
  local volume="$1" file="$2" image="$3"
  [[ -s "$file" ]] || return 1
  docker run --rm -i --pull never --network none --user 0 --entrypoint tar \
    --mount "type=volume,src=$volume,dst=/data" "$image" -C /data -xf - < "$file" \
    || return 1
}

old_version() {
  local port version
  if [[ -n "${EASHELL_OLD_VERSION:-}" ]]; then printf '%s' "${EASHELL_OLD_VERSION#v}"; return 0; fi
  port=$(env_get SERVER_PORT); port=${port:-18080}
  port=$(port_only "$port")
  version=$(curl -fsS -m 5 "http://127.0.0.1:${port}/api/v1/system/version" 2>/dev/null \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print((d.get("data") or {}).get("version",""))' 2>/dev/null || true)
  version=${version#v}
  if is_semver "$version"; then printf '%s' "$version"; return 0; fi
  version=$(env_get EASHELL_VERSION); version=${version#v}
  if is_semver "$version"; then printf '%s' "$version"; return 0; fi
  version=$(docker inspect -f '{{index .Config.Labels "org.opencontainers.image.version"}}' easyshell-server 2>/dev/null || true)
  version=${version#v}
  if is_semver "$version"; then printf '%s' "$version"; return 0; fi
  version=$(image_of easyshell-server | sed -n 's/.*:\([0-9][0-9.]*\).*/\1/p' || true)
  if is_semver "$version"; then printf '%s' "$version"; return 0; fi
  return 1
}

backup_112() {
  local stamp="$1" mysql="$2" db="$3" backup_dir="$4"
  local dump_size free_kb
  printf 'incomplete\n' > "$backup_dir/INCOMPLETE"
  cp -a "$ROOT/.env" "$backup_dir/dotenv"
  old_compose="$ROOT/docker-compose.yml"
  [[ -f "$ROOT/docker-compose.pre-upgrade.yml" ]] && old_compose="$ROOT/docker-compose.pre-upgrade.yml"
  cp -a "$old_compose" "$backup_dir/docker-compose.yml"
  if [[ -f "$ROOT/docker-compose.build.yml" ]]; then
    cp -a "$ROOT/docker-compose.build.yml" "$backup_dir/docker-compose.build.yml"
  fi
  chmod 700 "$backup_dir"; chmod 600 "$backup_dir/dotenv"
  OLD_MYSQL_IMAGE=$(image_of "$mysql")
  OLD_SERVER_IMAGE=$(image_of easyshell-server)
  OLD_WEB_IMAGE=$(image_of easyshell-web)
  OLD_SANDBOX_IMAGE=$(image_of easyshell-code-sandbox)
  OLD_SECRETS_VOLUME=$(volume_mount "$mysql" /secrets)
  OLD_REDIS_VOLUME=$(volume_mount easyshell-redis /usr/local/etc/redis)
  OLD_SANDBOX_SECRETS_VOLUME=$(volume_mount easyshell-code-sandbox /run/secrets)
  [[ -n "$OLD_MYSQL_IMAGE" && -n "$OLD_SERVER_IMAGE" && -n "$OLD_WEB_IMAGE" && -n "$OLD_SECRETS_VOLUME" ]] \
    || die "无法识别旧栈的镜像/卷。" "Cannot identify the old stack images/volumes."
  archive_volume "$OLD_SECRETS_VOLUME" "$backup_dir/secrets.tar" "$OLD_MYSQL_IMAGE" \
    || die "备份 secrets 卷失败。" "Failed to archive the secrets volume."
  [[ -z "$OLD_REDIS_VOLUME" ]] || archive_volume "$OLD_REDIS_VOLUME" "$backup_dir/redis-conf.tar" "$OLD_MYSQL_IMAGE" \
    || die "备份 Redis 配置失败。" "Failed to archive Redis configuration."
  [[ -z "$OLD_SANDBOX_SECRETS_VOLUME" ]] || archive_volume "$OLD_SANDBOX_SECRETS_VOLUME" "$backup_dir/sandbox-secrets.tar" "$OLD_MYSQL_IMAGE" \
    || die "备份 Sandbox secrets 失败。" "Failed to archive Sandbox secrets."
  docker exec "$mysql" sh -ec \
    'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysqldump -uroot --single-transaction --quick --routines --events --triggers --hex-blob --no-tablespaces --set-gtid-purged=OFF --default-character-set=utf8mb4 --databases "$1"' sh "$db" \
    > "$backup_dir/database.sql" || die "数据库导出失败。" "Database dump failed."
  [[ -s "$backup_dir/database.sql" ]] || die "数据库导出为空。" "Database dump is empty."
  dump_size=$(stat -c%s "$backup_dir/database.sql")
  free_kb=$(df -Pk "$ROOT" | awk 'NR==2 {print $4}')
  (( free_kb >= ((dump_size * 2 + 1023) / 1024 + 1024 * 1024) )) \
    || die "磁盘不足以完成 2 倍备份和迁移。" "Insufficient space for a 2x backup and migration."
  mysql_checksums "$mysql" "$db" "$backup_dir/checksums-before.txt" \
    || die "迁移前全表 checksum/行数失败。" "Pre-migration full-table checksum/row counts failed."
  if volume_exists "$(project_name)_mysql84_data"; then
    die "存在残留 mysql84_data 卷，拒绝再次迁移。" "A stale mysql84_data volume exists; refusing another migration."
  fi
  printf 'old_mysql=%s\nold_server=%s\nold_web=%s\nold_sandbox=%s\nold_secrets=%s\nproject=%s\n' \
    "$OLD_MYSQL_IMAGE" "$OLD_SERVER_IMAGE" "$OLD_WEB_IMAGE" "$OLD_SANDBOX_IMAGE" "$OLD_SECRETS_VOLUME" "$(project_name)" \
    > "$backup_dir/manifest.txt"
  rm -f "$backup_dir/INCOMPLETE"
  say "==> 备份完成：$backup_dir" "==> backup complete: $backup_dir"
}

restart_old_112() {
  local rc=$?
  trap - EXIT
  if [[ "${RESTART_OLD_ON_EXIT:-0}" == "1" ]]; then
    say "==> 升级中断；重新启动已停止的 1.1.2 旧应用" "==> upgrade interrupted; restarting the stopped 1.1.2 application"
    docker start easyshell-mysql easyshell-redis >/dev/null 2>&1 || true
    wait_health easyshell-mysql 180 || true
    wait_health easyshell-redis 60 || true
    docker start easyshell-server easyshell-web easyshell-code-sandbox >/dev/null 2>&1 || true
  fi
  exit "$rc"
}

rollback_112() {
  local backup_dir="$1" db="$2"
  trap - EXIT
  say "==> 升级失败，开始恢复 1.1.2 旧 MySQL、旧应用、旧 .env/secrets" \
      "==> upgrade failed; restoring 1.1.2 MySQL, application, .env and secrets"
  compose logs --no-color --tail=200 easyshell-mysql > "$backup_dir/new-mysql.log" 2>&1 || true
  compose logs --no-color --tail=100 easyshell-secrets > "$backup_dir/new-secrets.log" 2>&1 || true
  compose logs --no-color --tail=500 easyshell-server > "$backup_dir/new-server.log" 2>&1 || true
  compose logs --no-color --tail=150 easyshell-web > "$backup_dir/new-web.log" 2>&1 || true
  compose logs --no-color --tail=150 easyshell-db-user > "$backup_dir/new-db-user.log" 2>&1 || true
  compose logs --no-color --tail=150 easyshell-code-sandbox > "$backup_dir/new-sandbox.log" 2>&1 || true
  compose stop easyshell-web easyshell-server easyshell-code-sandbox easyshell-redis >/dev/null 2>&1 || true
  # The 2.0 sandbox is project-scoped (no fixed container_name in older builds);
  # remove it by service so a rollback leaves no 2.0 container behind.
  compose rm -sf easyshell-code-sandbox >/dev/null 2>&1 || true
  for name in easyshell-web easyshell-server easyshell-code-sandbox easyshell-redis easyshell-mysql easyshell-secrets easyshell-db-user; do
    docker rm -f "$name" >/dev/null 2>&1 || true
  done
  docker volume rm "$(project_name)_mysql84_data" >/dev/null 2>&1 || true
  restore_volume "$OLD_SECRETS_VOLUME" "$backup_dir/secrets.tar" "$OLD_MYSQL_IMAGE" || true
  [[ -z "$OLD_REDIS_VOLUME" ]] || restore_volume "$OLD_REDIS_VOLUME" "$backup_dir/redis-conf.tar" "$OLD_MYSQL_IMAGE" || true
  [[ -z "$OLD_SANDBOX_SECRETS_VOLUME" ]] || restore_volume "$OLD_SANDBOX_SECRETS_VOLUME" "$backup_dir/sandbox-secrets.tar" "$OLD_MYSQL_IMAGE" || true
  cp -a "$backup_dir/dotenv" "$ROOT/.env"
  cp -a "$backup_dir/docker-compose.yml" "$ROOT/docker-compose.yml"
  if [[ -f "$backup_dir/docker-compose.build.yml" ]]; then
    cp -a "$backup_dir/docker-compose.build.yml" "$ROOT/docker-compose.build.yml" || true
  fi
  COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
  say "==> 用备份的旧 compose/.env 重建 1.1.2 栈" "==> recreating the 1.1.2 stack from the backup compose and env"
  compose up -d --no-build --pull never || true
  if wait_health easyshell-mysql 180 && wait_health easyshell-redis 60 \
      && wait_health easyshell-server 180 && wait_health easyshell-web 60; then
    say "==> 已恢复到 1.1.2，服务健康。" "==> restored to 1.1.2; services are healthy."
  else
    say "==> 自动恢复未完全成功；请按 $backup_dir 手工恢复旧容器和卷。" \
        "==> automatic recovery was incomplete; restore old containers/volumes from $backup_dir."
  fi
  exit 1
}

check_112_clock() {
  # Validate the resolved service environment before the legacy engine swap.
  # The replacement must also start with just the persistent installation files.
  local offset
  offset=$(unset EASYSHELL_STORAGE_OFFSET; compose config --format json 2>/dev/null | python3 -c '
import json, re, sys
value = json.load(sys.stdin)["services"]["easyshell-server"]["environment"].get("EASYSHELL_STORAGE_OFFSET")
if not value or value == "-00:00" or not re.fullmatch(r"([+-](0[0-9]|1[0-3]):[0-5][0-9]|\+14:00)", value):
    sys.exit(1)
print(value)
' 2>/dev/null) || return 1
  [[ "${EASYSHELL_STORAGE_OFFSET-$offset}" == "$offset" ]]
}

update_112() {
  local old="$1" backup_dir stamp db="$DB_NAME"
  ((MAINTENANCE)) || die "1.1.2 升级需要 --maintenance-confirmed。" "1.1.2 upgrade requires --maintenance-confirmed."
  [[ "$old" == 1.1.2* || "${EASHELL_OLD_VERSION:-}" == 1.1.2* ]] \
    || die "只支持明确的 1.1.2 基线，检测到 $old。" "Only the explicit 1.1.2 baseline is supported; detected $old."
  COMPOSE_FILES=(-f "$ROOT/docker-compose.yml")
  check_112_clock || die "请确认历史时间偏移，在安装目录的 .env 设置 EASYSHELL_STORAGE_OFFSET，并确认新 Compose 已传递该值。" \
    "Verify the historical clock, persist EASYSHELL_STORAGE_OFFSET in the installation .env and ensure the new Compose passes it through."
  stamp=$(date -u +%Y%m%dT%H%M%SZ)
  backup_dir="$ROOT/backups/easyshell-$PRODUCT_VERSION-upgrade-$stamp"
  mkdir -p "$backup_dir"
  chmod 700 "$backup_dir"
  BACKUP_DIR="$backup_dir"
  say "==> 拉取 $PRODUCT_VERSION 镜像（维护前；升级使用 1.1.2 baseline + final 迁移链）" "==> pulling $PRODUCT_VERSION images before maintenance (1.1.2 baseline + final migration chain)"
  export EASHELL_VERSION="$PRODUCT_VERSION"
  export EASYSHELL_SERVER_IMAGE="laolupaojiao/easyshell-server:$PRODUCT_VERSION"
  export EASYSHELL_WEB_IMAGE="laolupaojiao/easyshell-web:$PRODUCT_VERSION"
  export EASYSHELL_CODE_SANDBOX_IMAGE="laolupaojiao/easyshell-code-sandbox:$PRODUCT_VERSION"
  compose pull || die "新镜像拉取失败，旧栈未停止。" "New image pull failed; the old stack was not stopped."
  say "==> 停止旧应用写入者并制作一致性备份" "==> stopping old application writers and making a consistent backup"
  RESTART_OLD_ON_EXIT=1
  trap restart_old_112 EXIT
  docker stop easyshell-web easyshell-server easyshell-code-sandbox easyshell-redis >/dev/null 2>&1 || true
  backup_112 "$stamp" easyshell-mysql "$db" "$BACKUP_DIR" || die "备份失败；旧应用将被重新启动。" "Backup failed; the old application will be restarted."
  RESTART_OLD_ON_EXIT=0
  say "==> 备份完成，迁移 MySQL 8.0 → 8.4" "==> backup complete; migrating MySQL 8.0 → 8.4"
  trap 'rollback_112 "$BACKUP_DIR" "$DB_NAME"' EXIT
  # Compose identifies containers by project/service labels; renaming them is not
  # enough and the new Compose would recreate them. Remove the old containers
  # after the backup, keep their images and data volumes, and recreate the old
  # stack from the backed-up compose/.env on rollback.
  say "==> 删除旧容器（保留旧镜像、数据卷和备份）" "==> removing old containers (images, data volumes and backup retained)"
  for name in easyshell-web easyshell-server easyshell-code-sandbox easyshell-redis easyshell-mysql easyshell-secrets easyshell-db-user; do
    if container_exists "$name"; then
      docker stop "$name" >/dev/null 2>&1 || true
      docker rm -f "$name" >/dev/null 2>&1 || true
    fi
  done
  # Replace old image overrides so the new stack cannot silently reuse 1.1.2/latest.
  python3 - "$ROOT/.env" "$PRODUCT_VERSION" <<'PY'
from pathlib import Path
import sys
p=Path(sys.argv[1]); v=sys.argv[2]
lines=p.read_text().splitlines()
out=[]
for line in lines:
    if line.startswith(('EASYSHELL_SERVER_IMAGE=','EASYSHELL_WEB_IMAGE=','EASYSHELL_CODE_SANDBOX_IMAGE=')):
        out.append('# upgraded-to-'+v+': '+line)
    elif line.startswith('EASHELL_VERSION='):
        out.append('EASHELL_VERSION='+v)
    else:
        out.append(line)
if not any(x.startswith('EASHELL_VERSION=') for x in out):
    out.append('EASHELL_VERSION='+v)
p.write_text('\n'.join(out)+'\n')
PY
  compose up -d --no-deps --no-build easyshell-secrets || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  wait_exited_ok easyshell-secrets 180 || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  compose up -d --no-deps --no-build easyshell-mysql || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  wait_health easyshell-mysql 300 || {
    say "==> MySQL 8.4 未健康；记录日志后回退" "==> MySQL 8.4 did not become healthy; logging and rolling back"
    compose logs --no-color --tail=200 easyshell-mysql || true
    rollback_112 "$BACKUP_DIR" "$DB_NAME"
  }
  if ! docker exec -i easyshell-mysql sh -ec 'export MYSQL_PWD="$(cat /secrets/db_password)"; exec mysql -uroot --default-character-set=utf8mb4' < "$backup_dir/database.sql"; then
    rollback_112 "$BACKUP_DIR" "$DB_NAME"
  fi
  mysql_checksums easyshell-mysql "$DB_NAME" "$backup_dir/checksums-after.txt" \
    || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  if ! diff -u "$backup_dir/checksums-before.txt" "$backup_dir/checksums-after.txt" >/dev/null; then
    say "==> 迁移后 checksum/行数不一致。" "==> migrated checksum/row counts differ."
    rollback_112 "$BACKUP_DIR" "$DB_NAME"
  fi
  mysql_check_tables easyshell-mysql "$DB_NAME" \
    || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  say "==> 启动 $PRODUCT_VERSION 应用" "==> starting the $PRODUCT_VERSION application"
  compose up -d --no-build || rollback_112 "$BACKUP_DIR" "$DB_NAME"
  if ! wait_all; then
    say "==> 新应用健康检查失败。" "==> new application health check failed."
    rollback_112 "$BACKUP_DIR" "$DB_NAME"
  fi
  trap - EXIT
  printf 'rollback_backup=%s\nold_mysql_volume=mysql_data\nold_containers=removed; recreate from the backed-up docker-compose.yml and dotenv\nmanual_rollback=restore database.sql, secrets.tar, dotenv and docker-compose.yml from this directory; then docker compose up -d --pull never\n' "$backup_dir" > "$backup_dir/ROLLBACK.txt"
  say "==> 1.1.2 → $PRODUCT_VERSION 升级完成；旧数据卷/镜像/备份保留，旧容器已移除，回滚信息：$backup_dir/ROLLBACK.txt" \
      "==> 1.1.2 → $PRODUCT_VERSION upgrade complete; old data volumes/images/backup retained, old containers removed; rollback: $backup_dir/ROLLBACK.txt"
  record_instance
  print_ready
}

download_bundle_to() {
  local dir="$1" base asset_status cache_bust
  base="${EASHELL_RELEASE_URL:-https://github.com/easyshell-ai/easyshell/releases/download/v$PRODUCT_VERSION}"
  # Avoid stale cache entries for historical releases that allowed same-tag refreshes.
  cache_bust=$(date +%s)
  mkdir -p "$dir/out"
  asset_status=$(curl -sIL --max-time 20 -o /dev/null -w '%{http_code}' "$base/easyshell-deploy.tar.gz?cb=$cache_bust" || true)
  [[ "$asset_status" == "200" ]] \
    || die "EasyShell $PRODUCT_VERSION 的发布资产尚不可用（HTTP $asset_status），请稍后重试。" \
         "Release assets for EasyShell $PRODUCT_VERSION are not available yet (HTTP $asset_status); please try again shortly."
  curl -fsSL "$base/easyshell-deploy.tar.gz?cb=$cache_bust" -o "$dir/easyshell-deploy.tar.gz" \
    || die "部署包下载失败：$base" "Deployment bundle download failed: $base"
  curl -fsSL "$base/SHA256SUMS?cb=$cache_bust" -o "$dir/SHA256SUMS" \
    || die "SHA256SUMS 下载失败。" "SHA256SUMS download failed."
  (cd "$dir" && grep ' easyshell-deploy.tar.gz$' SHA256SUMS | sha256sum -c -) \
    || die "部署包校验失败。" "Deployment bundle checksum failed."
  tar -xzf "$dir/easyshell-deploy.tar.gz" -C "$dir/out" --strip-components=1
  [[ -f "$dir/out/scripts/upgrade.sh" ]] || die "部署包缺少升级脚本。" "Deployment bundle is missing the upgrade script."
}

# Keep the installed entry point, scripts and Compose file in step with the
# release we just applied. The old Compose file is preserved for rollback, and
# user overrides such as docker-compose.preview.yml are left untouched.
refresh_installed_bundle() {
  local src="$1" name
  [[ -f "$src/install.sh" && -d "$src/scripts" ]] || return 1
  if [[ -f "$ROOT/docker-compose.yml" && ! -f "$ROOT/docker-compose.pre-upgrade.yml" ]]; then
    cp -a "$ROOT/docker-compose.yml" "$ROOT/docker-compose.pre-upgrade.yml"
  fi
  for name in docker-compose.yml VERSION; do
    if [[ -f "$src/$name" ]]; then
      cp -a "$src/$name" "$ROOT/$name.tmp.$$"
      mv -f "$ROOT/$name.tmp.$$" "$ROOT/$name"
    fi
  done
  cp -a "$src/install.sh" "$ROOT/install.sh.tmp.$$"
  chmod +x "$ROOT/install.sh.tmp.$$"
  mv -f "$ROOT/install.sh.tmp.$$" "$ROOT/install.sh"
  mkdir -p "$ROOT/scripts"
  cp -a "$src/scripts/." "$ROOT/scripts/"
}

# Normal update for 1.2+/2.x: back up, pull fixed images, preserve MySQL/Redis
# containers and volumes, then restart application services. No schema reset.
update_guarded() {
  local old="$1" app_only="${2:-0}" stamp backup_dir
  local -a compose_args=()
  ((MAINTENANCE)) || die "更新需要 --maintenance-confirmed。" "Update requires --maintenance-confirmed."
  [[ -x "$ROOT/scripts/upgrade.sh" ]] || die "缺少 scripts/upgrade.sh。" "scripts/upgrade.sh is missing."
  stamp=$(date -u +%Y%m%dT%H%M%SZ)
  backup_dir="$ROOT/backups/easyshell-upgrade-$stamp"
  say "==> 使用守卫升级路径：$old → $PRODUCT_VERSION" "==> using guarded upgrade path: $old → $PRODUCT_VERSION"
  PROJECT=""
  instance_resources update "$(cli_target)" || die "更新前无法核实安装归属。" "Cannot verify installation ownership before update."
  adapt_resources_env
  compose_args=(--compose-file "$ROOT/docker-compose.yml")
  if [[ -f "$ROOT/.easyshell-ownership.json" ]]; then
    compose_args+=(--compose-file "$ROOT/.easyshell-instance.json")
  fi
  local extra=() updater_tmp rc=0 image_override override_digest current_digest
  ((app_only)) && extra+=(--app-only)
  image_override=$(mktemp "${TMPDIR:-/tmp}/easyshell-images.XXXXXX.yml")
  cat >"$image_override" <<EOF
services:
  easyshell-server:
    image: laolupaojiao/easyshell-server:$PRODUCT_VERSION
  easyshell-secrets:
    image: laolupaojiao/easyshell-server:$PRODUCT_VERSION
  easyshell-web:
    image: laolupaojiao/easyshell-web:$PRODUCT_VERSION
  easyshell-code-sandbox:
    image: laolupaojiao/easyshell-code-sandbox:$PRODUCT_VERSION
EOF
  override_digest=$(sha256sum < "$image_override") || return 1
  override_digest=${override_digest%% *}
  compose_args+=(--compose-file "$image_override")
  updater_tmp=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-updater.XXXXXX")
  if ! download_bundle_to "$updater_tmp"; then
    rm -rf "$updater_tmp" "$image_override"
    return 1
  fi
  if ! instance_resources update "$(cli_target)" || ! current_digest=$(sha256sum < "$image_override") \
      || [[ "${current_digest%% *}" != "$override_digest" ]]; then
    rm -rf "$updater_tmp" "$image_override"
    die "升级前安装归属或配置发生变化。" "Installation ownership or configuration changed before upgrade."
  fi
  bash "$updater_tmp/out/scripts/upgrade.sh" "${compose_args[@]}" \
    --project "$(project_name)" \
    --backup-dir "$backup_dir" \
    --server-image "laolupaojiao/easyshell-server:$PRODUCT_VERSION" \
    --web-image "laolupaojiao/easyshell-web:$PRODUCT_VERSION" \
    --sandbox-image "laolupaojiao/easyshell-code-sandbox:$PRODUCT_VERSION" \
    --health-timeout "${HEALTH_TIMEOUT:-300}" --maintenance-confirmed "${extra[@]}" || rc=$?
  if ((rc != 0)); then
    rm -rf "$updater_tmp" "$image_override"
    return "$rc"
  fi
  if ! refresh_installed_bundle "$updater_tmp/out"; then
    say "警告：无法更新已安装的安装器和脚本；请重新运行官方安装命令。" \
        "Warning: could not refresh the installed installer and scripts; rerun the official install command."
  fi
  pin_env_version
  ( record_instance "$image_override" "$override_digest" ) || rc=$?
  rm -rf "$updater_tmp" "$image_override"
  ((rc == 0)) || return "$rc"
  print_ready
}

update_install() {
  [[ -f "$ROOT/.env" ]] \
    || die "未找到 EasyShell 安装（$ROOT 没有 .env）。请用 --dir 指定安装目录，或先运行 install。" \
         "No EasyShell installation found at $ROOT (missing .env). Pass --dir <install-dir> or run install first."
  [[ -f "$ROOT/docker-compose.yml" ]] || die "目录中没有 docker-compose.yml。" "The directory has no docker-compose.yml."
  DB_NAME=$(env_get MYSQL_DATABASE)
  DB_NAME=${DB_NAME:-easyshell}
  check_ports
  check_resources
  local old
  old=$(old_version || true)
  [[ -n "$old" ]] || die "无法识别已安装的 EasyShell 版本。请设置 EASHELL_OLD_VERSION=2.0.x 后重试，例如：EASHELL_OLD_VERSION=2.0.2 ./install.sh update --maintenance-confirmed。" \
       "Cannot identify the installed EasyShell version. Set EASHELL_OLD_VERSION to the installed 2.x version and retry, for example: EASHELL_OLD_VERSION=2.0.2 ./install.sh update --maintenance-confirmed."
  if ((DRY_RUN)); then
    say_plan
    say "dry-run：旧版本 $old，将备份并升级到 $PRODUCT_VERSION。" "dry-run: old version $old; would back up and upgrade to $PRODUCT_VERSION."
    return 0
  fi
  case "$old" in
    1.1.2*) adapt_resources_env; update_112 "$old" ;;
    1.2.*) update_guarded "$old" 0 ;;
    2.*) update_guarded "$old" 1 ;;
    *) die "不支持从 $old 自动升级。如果实际版本是 2.x，请设置 EASHELL_OLD_VERSION=2.0.2 后重试。" \
         "Automatic upgrade from $old is unsupported. If the installed version is 2.x, set EASHELL_OLD_VERSION=2.0.2 and retry." ;;
  esac
}

instance_dir() {
  local recorded dir
  if [[ "$REQUESTED_ACTION" == uninstall && -n "${EASHELL_UNINSTALL_DIR:-}" ]]; then
    [[ -z "$TARGET_DIR" || "$TARGET_DIR" == "$EASHELL_UNINSTALL_DIR" ]] || return 1
    [[ -f "$EASHELL_UNINSTALL_DIR/.env" ]] || return 1
    printf '%s' "$EASHELL_UNINSTALL_DIR"; return 0
  fi
  if [[ -n "$TARGET_DIR" ]]; then
    [[ -f "$TARGET_DIR/.env" ]] || return 1
    printf '%s' "$TARGET_DIR"; return 0
  fi
  if [[ -f "$ROOT/.env" ]]; then printf '%s' "$ROOT"; return 0; fi
  # Never redirect an explicit bundle install to another root discovered by
  # container name or the per-user state file.
  if [[ "$REQUESTED_ACTION" == install && -f "$ROOT/$COMPOSE_FILE" ]]; then return 1; fi
  if [[ "$REQUESTED_ACTION" == uninstall && ( -e "$ROOT/.easyshell-installed" || -e "$ROOT/.easyshell-ownership.json" ) ]]; then
    return 1
  fi
  if [[ -f "$STATE_FILE" ]]; then
    if [[ "$REQUESTED_ACTION" == uninstall ]]; then
      [[ ! -L "$STATE_FILE" && "$(realpath -- "$STATE_FILE")" == "$STATE_FILE" ]] || return 1
      IFS= read -r recorded < "$STATE_FILE" || return 1
      printf '%s\n' "$recorded" | cmp -s - "$STATE_FILE" || return 1
    else
      IFS= read -r recorded < "$STATE_FILE" || true
    fi
    if [[ -n "$recorded" && -f "$recorded/.env" ]]; then printf '%s' "$recorded"; return 0; fi
  fi
  [[ "$REQUESTED_ACTION" != uninstall ]] || return 1
  if dir=$(docker_instance_dir); then printf '%s' "$dir"; return 0; fi
  if [[ -f "$HOME/easyshell/.env" ]]; then printf '%s' "$HOME/easyshell"; return 0; fi
  return 1
}

interactive_shell() {
  [[ -t 1 && -r /dev/tty && -w /dev/tty ]]
}

choose_action() {
  local dir installed answer choice
  if ! dir=$(instance_dir); then
    INSTANCE_FOUND=0
    if [[ "$REQUESTED_ACTION" == "auto" ]]; then ACTION="install"; fi
    return 0
  fi
  INSTANCE_FOUND=1
  ROOT="$dir"
  if ((!BUILD)); then COMPOSE_FILES=(-f "$ROOT/docker-compose.yml"); fi
  if [[ "$REQUESTED_ACTION" != "auto" ]]; then return 0; fi
  if [[ -f "$ROOT/.easyshell-ownership.json" && ! -L "$ROOT/.easyshell-ownership.json" ]] \
      && python3 -I -c 'import json,sys; sys.exit(json.load(sys.stdin).get("phase") != "pending")' < "$ROOT/.easyshell-ownership.json"; then
    ACTION=install
    return 0
  fi
  if ! interactive_shell; then
    # Non-interactive reruns keep the existing auto-update behavior, which still
    # requires an explicit --maintenance-confirmed on the command line.
    ACTION="update"
    return 0
  fi
  installed=$(old_version || true)
  installed=${installed:-unknown}
  local default_choice=1
  [[ "$installed" == "unknown" ]] && default_choice=2
  while true; do
    {
      say "" ""
      say "EasyShell 已安装在 $dir（版本 $installed）。" "EasyShell is already installed in $dir (version $installed)."
      if [[ "$installed" == "unknown" ]]; then
        say "未能识别已安装版本；更新前请设置 EASHELL_OLD_VERSION（例如 2.0.2）。" "Could not identify the installed version; set EASHELL_OLD_VERSION (for example 2.0.2) before updating."
      fi
      say "  1) 更新" "  1) Update"
      say "  2) 状态" "  2) Status"
      say "  3) 卸载（删除数据和安装目录）" "  3) Uninstall (delete data and installation)"
      say "  4) 退出" "  4) Exit"
    } >/dev/tty
    prompt "选择 [$default_choice]: " "Choice [$default_choice]: " >/dev/tty
    read -r choice </dev/tty || choice="4"
    choice=${choice:-$default_choice}
    case "$choice" in
      1)
        if [[ "$installed" == 1.1.2* ]]; then
          prompt '这是 1.1.2 大版本升级：会备份数据库和数据卷，启动 MySQL 8.4 并恢复备份，旧数据卷保留用于回滚，不会把数据库重置为空。继续？[y/N] ' 'This is the 1.1.2 major upgrade: it backs up the database and volumes, starts MySQL 8.4, restores the backup, and keeps the old volumes for rollback. The database is not reset to empty. Continue? [y/N] ' >/dev/tty
        else
          prompt '更新会备份数据库和数据卷，保留现有数据，只重建应用容器（不会清空数据库）。请确认已停止外部写入并检查运行中的任务。继续？[y/N] ' 'Update backs up the database and volumes, keeps existing data, and recreates only application containers (the database is not reset). Confirm writers are fenced and active work reviewed. Continue? [y/N] ' >/dev/tty
        fi
        read -r answer </dev/tty || answer=""
        [[ "$answer" =~ ^[Yy]$ ]] || { say "已取消。" "Cancelled."; exit 0; }
        MAINTENANCE=1
        ACTION="update"
        return 0 ;;
      2)
        ACTION="status"
        return 0 ;;
      3)
        prompt '卸载会永久删除容器、数据卷和安装目录；继续？[y/N] ' 'Uninstall permanently removes containers, data volumes and the installation; continue? [y/N] ' >/dev/tty
        read -r answer </dev/tty || answer=""
        [[ "$answer" =~ ^[Yy]$ ]] || { say "已取消。" "Cancelled."; exit 0; }
        ASSUME_YES=1
        ACTION="uninstall"
        return 0 ;;
      4|"")
        exit 0 ;;
      *)
        say "无效选择。" "Invalid choice." ;;
    esac
  done
}

# ---------- release bundle ----------

remote_bundle() {
  local base dir tmp asset_status cache_bust
  # The outer installer already showed the banner; bundle re-execs stay quiet.
  export EASHELL_NO_BANNER=1
  base="${EASHELL_RELEASE_URL:-https://github.com/easyshell-ai/easyshell/releases/download/v$PRODUCT_VERSION}"
  # Avoid stale cache entries for historical releases that allowed same-tag refreshes.
  cache_bust=$(date +%s)
  dir="${TARGET_DIR:-$HOME/easyshell}"
  tmp=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-bundle.XXXXXX")
  trap 'rm -rf "${tmp:-}"' EXIT
  if ((BUILD)); then die "release bundle 不支持 --build。" "Release bundles do not support --build."; fi
  asset_status=$(curl -sIL --max-time 20 -o /dev/null -w '%{http_code}' "$base/easyshell-deploy.tar.gz?cb=$cache_bust" || true)
  [[ "$asset_status" == "200" ]] \
    || die "EasyShell $PRODUCT_VERSION 的发布资产尚不可用（HTTP $asset_status），请稍后重试。" \
         "Release assets for EasyShell $PRODUCT_VERSION are not available yet (HTTP $asset_status); please try again shortly."
  say "==> 下载 EasyShell $PRODUCT_VERSION 部署包" "==> downloading EasyShell $PRODUCT_VERSION bundle"
  curl -fsSL "$base/easyshell-deploy.tar.gz?cb=$cache_bust" -o "$tmp/easyshell-deploy.tar.gz" \
    || die "部署包下载失败：$base" "Deployment bundle download failed: $base"
  curl -fsSL "$base/SHA256SUMS?cb=$cache_bust" -o "$tmp/SHA256SUMS" \
    || die "SHA256SUMS 下载失败。" "SHA256SUMS download failed."
  (cd "$tmp" && grep ' easyshell-deploy.tar.gz$' SHA256SUMS | sha256sum -c -) \
    || die "部署包校验失败。" "Deployment bundle checksum failed."
  mkdir -p "$tmp/out"
  tar -xzf "$tmp/easyshell-deploy.tar.gz" -C "$tmp/out" --strip-components=1
  [[ -f "$tmp/out/install.sh" && -f "$tmp/out/docker-compose.yml" ]] \
    || die "部署包内容不完整。" "Deployment bundle is incomplete."
  if [[ -f "$dir/.env" ]]; then
    [[ "$ACTION" == "update" || "$ACTION" == "install" ]] \
      || die "目标目录已有安装；请使用 update。" "Target directory already has an installation; use update."
    ((MAINTENANCE)) || die "更新需要 --maintenance-confirmed。" "Update requires --maintenance-confirmed."
    if ((DRY_RUN)); then
      probe=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-dryrun.XXXXXX")
      cp -a "$dir/.env" "$probe/.env"
      cp -a "$tmp/out/." "$probe/"
      chmod +x "$probe/install.sh"
      rm -rf "$tmp"
      "$probe/install.sh" update --dry-run --version "$PRODUCT_VERSION"
      rc=$?
      rm -rf "$probe"
      exit "$rc"
    fi
    if [[ ! -f "$dir/docker-compose.pre-upgrade.yml" ]]; then
      cp -a "$dir/docker-compose.yml" "$dir/docker-compose.pre-upgrade.yml.tmp.$$"
      mv -f "$dir/docker-compose.pre-upgrade.yml.tmp.$$" "$dir/docker-compose.pre-upgrade.yml"
    fi
    cp -a "$tmp/out/install.sh" "$dir/install.sh.tmp.$$"
    mv -f "$dir/install.sh.tmp.$$" "$dir/install.sh"
    cp -a "$tmp/out/docker-compose.yml" "$dir/docker-compose.yml.tmp.$$"
    mv -f "$dir/docker-compose.yml.tmp.$$" "$dir/docker-compose.yml"
    if [[ -f "$tmp/out/docker-compose.build.yml" ]]; then
      cp -a "$tmp/out/docker-compose.build.yml" "$dir/docker-compose.build.yml.tmp.$$"
      mv -f "$dir/docker-compose.build.yml.tmp.$$" "$dir/docker-compose.build.yml"
    fi
    mkdir -p "$dir/scripts"
    cp -a "$tmp/out/scripts/." "$dir/scripts/" 2>/dev/null || true
    chmod +x "$dir/install.sh"
    rm -rf "$tmp"
    exec "$dir/install.sh" update --version "$PRODUCT_VERSION" --maintenance-confirmed
  fi
  [[ "$ACTION" == "install" || "$ACTION" == "auto" ]] \
    || die "目标目录不是安装目录。" "Target directory is not an installation."
  if [[ -d "$dir" && -n "$(ls -A "$dir" 2>/dev/null || true)" ]]; then
    local unexpected=0 entry base
    [[ -f "$dir/install.sh" && -f "$dir/docker-compose.yml" ]] || unexpected=1
    while IFS= read -r -d '' entry; do
      base=$(basename "$entry")
      case "$base" in
        install.sh|docker-compose.yml|docker-compose.build.yml|docker-compose.trial.yml|docker-compose.pre-upgrade.yml|.env.example|VERSION|scripts|.easyshell-installed) ;;
        *) unexpected=1 ;;
      esac
    done < <(find "$dir" -mindepth 1 -maxdepth 1 -print0 2>/dev/null)
    ((unexpected == 0)) \
      || die "目标目录包含未知文件且没有 .env；拒绝覆盖。请使用 --dir 指定新目录。" \
           "Target directory contains unknown files and no .env; refusing to overwrite. Use --dir for a new directory."
    say "==> 检测到未完成的安装 bundle；复用目录并继续" \
        "==> incomplete installation bundle found; reusing the directory and continuing"
  fi
  if ((DRY_RUN)); then
    probe=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-dryrun.XXXXXX")
    cp -a "$tmp/out/." "$probe/"
    chmod +x "$probe/install.sh"
    rm -rf "$tmp"
    "$probe/install.sh" install --dry-run --version "$PRODUCT_VERSION"
    rc=$?
    rm -rf "$probe"
    exit "$rc"
  fi
  mkdir -p "$dir"
  cp -a "$tmp/out/." "$dir/"
  chmod +x "$dir/install.sh"
  rm -rf "$tmp"
  exec "$dir/install.sh" install --version "$PRODUCT_VERSION"
}

lifecycle_action() {
  local action="$1"
  case "$action" in
    start|restart|stop)
      instance_resources lifecycle "$(cli_target)" || die "无法核实安装归属。" "Cannot verify installation ownership."
      COMPOSE_FILES=(-f "$ROOT/$COMPOSE_FILE")
      if [[ -f "$ROOT/.easyshell-ownership.json" ]]; then COMPOSE_FILES+=(-f "$ROOT/.easyshell-instance.json"); fi
      ;;
    *) PROJECT="$(project_from_labels || true)" ;;
  esac
  adapt_resources_env
  case "$action" in
    start)
      say "==> 启动 EasyShell" "==> starting EasyShell"
      start_existing_stack
      print_ready ;;
    stop)
      say "==> 停止 EasyShell（数据卷保留）" "==> stopping EasyShell (data volumes are kept)"
      active_compose stop || die "停止失败。" "Stop failed."
      say "已停止。使用 easyshell start 重新启动。" "Stopped. Use easyshell start to start it again." ;;
    restart)
      say "==> 重启 EasyShell" "==> restarting EasyShell"
      start_existing_stack
      print_ready ;;
    logs)
      if [[ -n "${EASHELL_LOG_SERVICE:-}" ]]; then
        active_compose logs -f --tail=200 "$EASHELL_LOG_SERVICE"
      else
        active_compose logs -f --tail=200
      fi ;;
    url)
      local web server web_host web_port
      web=$(env_get WEB_PORT); web=${web:-18880}
      server=$(env_get SERVER_PORT); server=${server:-18080}
      web_host=${web%:*}; web_port=${web##*:}
      if [[ "$web" != *:* ]]; then web_host=localhost; web_port=$web; fi
      [[ "$web_host" == 0.0.0.0 || "$web_host" == "::" || -z "$web_host" ]] && web_host=localhost
      printf 'URL=http://%s:%s\nSetup=http://%s:%s/setup\nHealth=http://127.0.0.1:%s/actuator/health\n' \
        "$web_host" "$web_port" "$web_host" "$web_port" "$server" ;;
    token)
      active_compose exec -T easyshell-server cat /secrets/setup_token \
        || die "无法读取 setup token；请确认 easyshell-server 正在运行。" "Could not read the setup token; make sure easyshell-server is running." ;;
    *) die "未知生命周期动作：$action" "Unknown lifecycle action: $action" ;;
  esac
}

confirm_full_uninstall() {
  local answer
  ((ASSUME_YES)) && return 0
  interactive_shell \
    || die "完整卸载会永久删除数据；非交互模式请加 --yes。" \
         "Full uninstall is destructive; pass --yes in non-interactive mode."
  {
    say "" ""
    say "完整卸载将永久删除：" "Full uninstall permanently removes:"
    say "  - 容器和网络" "  - containers and networks"
    say "  - MySQL/Redis、密钥和沙箱数据卷" "  - MySQL/Redis, secret and sandbox volumes"
    say "  - 共享镜像保留" "  Shared image references are retained."
    say "  - 安装文件和命令（保留备份目录）" "  - installation files at $ROOT and the command (backups retained)"
  } >/dev/tty
  prompt '确认完整卸载？[y/N] ' 'Confirm full uninstall? [y/N] ' >/dev/tty
  read -r answer </dev/tty || answer=""
  [[ "$answer" =~ ^[Yy]$ ]]
}

# Keep this with the standalone installer: never source cleanup code from --dir.
# Compose down reselects an entire project. Select immutable container/network
# IDs instead, and bind named volumes to the installation across --keep-data.
instance_resources() {
  python3 -I - "$1" "$ROOT" "$(project_name)" "$STATE_FILE" "$SYSTEM_STATE_FILE" "$2" "$DRY_RUN" "$KEEP_DATA" "$SUDO" "$COMPOSE_FILE" "${3:-}" "${4:-}" <<'PY'
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile

mode, directory, project, state, system, target, dry, keep, sudo, filename, override, digest = sys.argv[1:]
root = Path(directory)
compose = root / filename
overlay = root / '.easyshell-instance.json'
backups = root / 'backups'
owner_label = 'ai.easyshell.instance'
marker = root / '.easyshell-installed'
receipt = root / '.easyshell-ownership.json'
legacy = root / '.easyshell-legacy-update.json'
source = root / 'scripts/easyshell-cli.sh'
prefix = 'com.docker.compose.'
services = ['easyshell-' + name for name in (
    'web', 'server', 'code-sandbox', 'db-user', 'redis', 'mysql', 'secrets')]

def require(condition, message):
    if not condition:
        sys.exit('Ownership check failed: ' + str(message))

def regular(path):
    require(path.is_absolute() and path.resolve() == path and path.is_file()
            and path.stat().st_nlink == 1, path)
    return path

def identity(path):
    info = path.stat()
    return [info.st_dev, info.st_ino]

def fingerprint(path):
    return identity(regular(path)) + [hashlib.sha256(path.read_bytes()).hexdigest()]

def docker(*args):
    return subprocess.check_output(['docker', *args], stdin=subprocess.DEVNULL).decode()

def inspect(kind, key):
    item, = json.loads(docker(kind, 'inspect', key))
    require(item['Name' if kind == 'volume' else 'Id'] == key, key)
    return item

def listed(kind):
    args = ['ps', '-aq', '--no-trunc'] if kind == 'container' else [kind, 'ls', '-q']
    if kind == 'network':
        args.append('--no-trunc')
    keys = docker(*args, '--filter', 'label=' + prefix + 'project=' + project).splitlines()
    for key in keys:
        require(re.fullmatch(r'[a-zA-Z0-9_.-]+' if kind == 'volume' else '[a-f0-9]{64}', key), kind)
    return set(keys)

def shipped_override(item, service, files):
    # v2.0.7 removed its generated image override before recording the new
    # bundle. Never load that path or use this handover for deletion.
    require(saved is None and mode in ('update', 'lifecycle') and not os.path.lexists(legacy), files)
    parts = files.split(',')
    require(parts[0] == str(compose) and len(parts) in (2, 3) and parts[2:] in ([], ['-']), files)
    temp = Path(parts[1])
    require(str(temp) == parts[1] and temp.is_absolute() and temp.parent in (Path('/tmp'), Path(os.getenv('TMPDIR', '/tmp')))
            and temp.resolve() == temp and not os.path.lexists(temp)
            and re.fullmatch(r'easyshell-images\.[a-zA-Z0-9]{6}\.yml', temp.name), files)
    regular(root / 'docker-compose.pre-upgrade.yml')
    require(regular(Path(target)).read_bytes() == source.read_bytes(), 'legacy command')
    version = regular(marker).read_text().strip()
    require(regular(root / 'VERSION').read_text().strip() == version and
            [line for line in (root / '.env').read_text().splitlines() if line.startswith('EASHELL_VERSION=')]
            == ['EASHELL_VERSION=' + version], 'legacy version')
    image = 'easyshell-server' if service == 'easyshell-secrets' else service
    require(image in ('easyshell-server', 'easyshell-web', 'easyshell-code-sandbox')
            and item['Config']['Image'] == 'laolupaojiao/' + image + ':' + version, 'legacy image')
    state_files()
    handover.add(files)
    require(len(handover) == 1, 'conflicting legacy overrides')

def owned_container(cid):
    item = inspect('container', cid)
    labels = item['Config']['Labels']
    service = labels[prefix + 'service']
    require(service in declared['services'] and service in services
            and declared['services'][service]['container_name'] == service
            and item['Name'] == '/' + service and labels[prefix + 'project'] == project
            and labels[prefix + 'project.working_dir'] == directory
            and labels.get(owner_label) == owner
            and labels[prefix + 'oneoff'].lower() == 'false', cid)
    files = labels[prefix + 'project.config_files']
    if files not in configurations:
        shipped_override(item, service, files)
    return service, item

def resource(kind, key):
    item = inspect(kind, key)
    labels = item['Labels']
    name = labels[prefix + kind]
    spec = declared[kind + 's'][name]
    require(labels[prefix + 'project'] == project and labels.get(owner_label) == owner and not spec.get('external')
            and item['Name'] == spec['name'] == project + '_' + name, key)
    if kind == 'network':
        require(isinstance(item['Containers'], dict) and set(item['Containers']) <= container_ids, key)
        return key
    require(item['Driver'] == 'local' and not item.get('Options') and item['CreatedAt'], key)
    return [item['CreatedAt'], item['Labels']]

def references(kind, key):
    ids = docker('ps', '-aq', '--no-trunc', '--filter', kind + '=' + key).splitlines()
    require(set(ids) <= container_ids, 'shared ' + key)

def validate_root():
    require(directory == str(root.resolve()) and len(root.parts) >= 3 and root.is_dir()
            and root != Path.home().resolve() and root not in Path.home().resolve().parents
            and not os.path.ismount(root) and (mode != 'remove' or not os.path.lexists(root / '.git'))
            and '\n' not in directory and ',' not in directory, directory)
    for path in (compose, root / 'install.sh', source):
        regular(path)
    if mode != 'prepare' or os.path.lexists(root / '.env'):
        regular(root / '.env')
    if mode in ('record', 'remove') or os.path.lexists(marker):
        require(re.fullmatch(r'(?:installed|v?\d+\.\d+\.\d+([.-][A-Za-z0-9_.-]+)?)\n',
                             regular(marker).read_text()), marker)
    if os.path.lexists(backups):
        require(backups.is_dir() and backups.resolve() == backups and not os.path.ismount(backups), backups)
    require(re.fullmatch('[a-z0-9][a-z0-9_-]*', project), 'project')

def bundle_files(recording=False):
    # Never recursively claim backups, other installations or added user files.
    names = {'.env', '.env.example', 'VERSION', 'verified-release-set.json', 'install.sh',
             'docker-compose.yml', 'docker-compose.pre-upgrade.yml', 'docker-compose.build.yml',
             'docker-compose.trial.yml', marker.name, receipt.name, overlay.name}
    scripts = {'backup-common', 'backup', 'deploy', 'easyshell-cli', 'init-secrets',
               'mysql84-entrypoint', 'server-entrypoint', 'upgrade-db-app-user', 'upgrade',
               'test-docker-upgrade', 'test-install-os', 'test-install-resume', 'test-release-discovery',
               'test-sandbox-runtime', 'test-sandbox-secrets', 'test-uninstall'}
    scripts = {s + '.sh' for s in scripts} | {'upgrade_clock.py'}
    files = {}
    for path in root.iterdir():
        if path == backups or (recording and path == receipt):
            continue
        if path == source.parent:
            require(path.resolve() == path and not os.path.ismount(path), path)
            for script in path.iterdir():
                require(script.name in scripts, script)
                files[script] = fingerprint(script)
        else:
            require(path.name in names, path)
            files[path] = fingerprint(path)
    return files

def manifest(files):
    # Lifecycle commands update .env in place; bind its identity, not its values.
    return {str(p.relative_to(root)): stamp[:2] if p == root / '.env' else stamp
            for p, stamp in files.items() if p != receipt}

def state_bytes(path):
    regular(path)
    if str(path) == system and sudo:
        return subprocess.check_output([sudo, 'cat', '--', system])
    return path.read_bytes()

def remove_file(path):
    if sudo and str(path) in (system, '/usr/local/bin/easyshell'):
        subprocess.check_call([sudo, 'rm', '--', str(path)])
    else:
        path.unlink()
    require(not os.path.lexists(path), path)

def state_files():
    expected = os.fsencode(directory + '\n')
    paths = [Path(p) for p in dict.fromkeys((state, system)) if os.path.lexists(p)]
    require(Path(state) in paths and all(state_bytes(p) == expected for p in paths),
            'conflicting installation records')
    if target == '/usr/local/bin/easyshell':
        require(Path(system) in paths, 'missing system installation record')
    return {str(p): identity(p) for p in paths}

def cli_files(saved):
    require(state_files() == saved['records'], 'changed installation records')
    require(saved['cli'] == target and target, 'CLI path')
    require(os.environ.get('EASHELL_UNINSTALL_COMMAND', target) == target, 'invoked command path')
    cli = Path(target)
    require(root not in cli.parents and fingerprint(cli) == saved['command']
            and cli.read_bytes() == regular(source).read_bytes(), cli)
    return cli, [Path(p) for p in saved['records']]

def write_receipt(value, destination=receipt):
    with tempfile.NamedTemporaryFile(mode='w', dir=root, delete=False) as out:
        json.dump(value, out)
        out.flush()
        os.fsync(out.fileno())
    os.replace(out.name, destination)

def owner_config(token):
    return {section: {name: {'labels': {owner_label: token}} for name in declared.get(section, {})}
            for section in ('services', 'networks', 'volumes')}

def check_names():
    # Compose can reuse an existing name even if its project label is absent.
    # This census can only veto creation; its output never selects a deletion.
    for kind, known in [('volume', volumes), ('network', networks)]:
        names = set()
        for name, spec in declared.get(kind + 's', {}).items():
            require(not spec.get('external') and spec['name'] == project + '_' + name, name)
            names.add(spec['name'])
        if kind == 'volume':
            require(names.intersection(docker('volume', 'ls', '-q').splitlines()) <= set(known),
                    'unattributed volume name')
        else:
            for row in docker('network', 'ls', '--no-trunc', '--format', '{{.Name}} {{.ID}}').splitlines():
                name, key = row.split()
                require(name not in names or key in known, 'unattributed network ' + name)
    for row in docker('ps', '-a', '--no-trunc', '--format', '{{.Names}} {{.ID}}').splitlines():
        name, key = row.split()
        require(name not in declared['services'] or containers.get(name) == key, 'unattributed container ' + name)

def implicit_mysql_volume(item, actual):
    # The stock MySQL image created a scratch volume even for the exited SQL client.
    # Never adopt a user mount, a named project volume or a shared volume.
    dest = '/var/lib/mysql'
    name, = [key for key, path in actual.items() if path == dest]
    config = item['Config']
    host = item['HostConfig']
    require(config['Image'] == declared['services']['easyshell-db-user']['image']
            and config['Image'].startswith('mysql:') and dest in config['Volumes']
            and re.fullmatch('[a-f0-9]{64}', name) and not host.get('VolumesFrom')
            and not any(m.get('Target') == dest for m in host.get('Mounts') or [])
            and not any(dest in bind.split(':') for bind in host.get('Binds') or []), 'MySQL client mount')
    volume = inspect('volume', name)
    require(volume['Driver'] == 'local' and not volume.get('Options')
            and volume['Labels'] == {'com.docker.volume.anonymous': ''}
            and docker('ps', '-aq', '--no-trunc', '--filter', 'volume=' + name).splitlines() == [item['Id']],
            'MySQL client scratch volume')
    return name

def restore_pending_installer():
    # Only migrate unmodified 2.0.8/9 deployment bundles with a matching pending receipt.
    version = regular(root / 'VERSION').read_text().strip()
    require(version in ('2.0.8', '2.0.9') and
            [line for line in regular(root / '.env').read_text().splitlines() if line.startswith('EASHELL_VERSION=')]
            == ['EASHELL_VERSION=' + version]
            and fingerprint(root / 'install.sh')[2] == '45ab16867a0ccc1ae959722ceafd4463a43a4bf86da72765bfd68c287712b437',
            'original release bundle')
    fixed = Path(resume) / 'out'
    require(fingerprint(fixed / 'docker-compose.yml')[2] == '6bc485d99e20250d7bf247380afde94837b388cf9f693bd67e598cca1b7a33c1'
            and regular(fixed / 'VERSION').read_text().strip() == '2.0.9', 'corrected release bundle')
    installer = regular(fixed / 'install.sh').read_bytes()
    corrected = (fixed / 'docker-compose.yml').read_bytes().replace(b'2.0.9', version.encode())
    original = {'2.0.8': 'f213bafeb8f8e6b2d1f4191e21aea09e8fcd3100d036632ee9fca672165e41f4',
                '2.0.9': '333150db243699996dadcaf416dcb2b20bf8b8924fac21079968d1f9d75717a7'}
    current = fingerprint(compose)
    require(current == saved['compose'] and current[2] == original[version]
            or compose.read_bytes() == corrected and saved['compose'][2] in (original[version], current[2]),
            'changed Compose file')
    bundle_files(recording=True)
    if scratch:
        cid = containers['easyshell-db-user']
        _, item = owned_container(cid)
        require(item['State']['Status'] == 'exited' and item['State']['ExitCode'] == 0
                and implicit_mysql_volume(item, {m['Name']: m['Destination'] for m in item['Mounts']
                                                 if m['Type'] == 'volume'}) == scratch, 'completed database client')
        docker('rm', '-v', cid)
    def replace_file(path, content, permissions):
        with tempfile.NamedTemporaryFile(mode='wb', dir=root, delete=False) as out:
            out.write(content)
            os.fchmod(out.fileno(), permissions)
        os.replace(out.name, path)
    if compose.read_bytes() != corrected:
        require(fingerprint(compose) == saved['compose'], 'changed Compose file')
        replace_file(compose, corrected, 0o644)
    write_receipt(dict(saved, compose=fingerprint(compose)))
    replace_file(root / 'install.sh', installer, 0o755)
    print('Recovered the pending installation; application data and credentials retained.')

def prepare():
    # Use the verified inventory: a failed volume lookup must not be interpreted
    # as a fresh database. Check only services declared by this installation.
    declared_volumes = declared.get('volumes', {})
    if project + '_mysql84_data' in volumes:
        for secret in ('easyshell_secrets', 'db_root_secret'):
            if secret in declared_volumes:
                require(declared_volumes[secret]['name'] in volumes, 'missing MySQL secret volume ' + secret)
    for path in (Path(state), Path(system)):
        if os.path.lexists(path):
            require(state_bytes(path) == os.fsencode(directory + '\n'), 'conflicting installation records')
    if saved is not None:
        if saved['phase'] == 'installed' or os.path.lexists(target):
            cli_files(saved)
            require(saved['marker'] == fingerprint(marker), 'changed installation marker')
        else:
            require(saved['cli'] == target, 'pending command path')
        if resume:
            restore_pending_installer()
        else:
            require(saved['compose'] == fingerprint(compose), 'changed Compose file')
        return
    require(not (container_ids or networks or volumes or os.path.lexists(marker)
                 or os.path.lexists(overlay) or os.path.lexists(target)), 'existing project without ownership proof')
    token = secrets.token_hex(24)
    # Compose carries the nonce on every resource, including resources created
    # before the first container. A partial receipt never authorizes removal.
    with overlay.open('x') as out:
        json.dump(owner_config(token), out)
        out.flush()
        os.fsync(out.fileno())
    write_receipt(dict(instance, phase='pending', cli=target, owner=token, overlay=fingerprint(overlay),
                       compose=fingerprint(compose), configurations=[]))

def record():
    cli = Path(target)
    require(target and regular(cli).read_bytes() == regular(source).read_bytes(), 'CLI')
    if saved['phase'] == 'pending':
        cli_files(saved)
    require('easyshell-server' in containers and set(volumes) == mounted, 'live instance')
    files = {} if os.path.lexists(root / '.git') else manifest(bundle_files(recording=True))
    write_receipt(dict(instance, phase='installed', owner=owner, overlay=fingerprint(overlay),
                       compose=fingerprint(compose), marker=fingerprint(marker), configurations=sorted(observed),
                       records=state_files(), cli=target, command=fingerprint(cli), volumes=volumes, files=files))

def remove():
    receipt_stamp = fingerprint(receipt)
    require(saved['compose'] == fingerprint(compose) and saved['marker'] == fingerprint(marker), 'installation identity')
    retained = identity(backups) if backups.exists() else None
    if keep == '0':
        files = bundle_files()
        require(manifest(files) == saved['files'], 'changed installation files')
    if keep == '0' or 'EASHELL_UNINSTALL_COMMAND' in os.environ:
        cli, records = cli_files(saved)
    for kind, keys in [('network', networks), ('volume', volumes if keep == '0' else {})]:
        for key in keys:
            references(kind, key)
    # Neither a published tag nor its digest proves exclusive ownership. A
    # stopped or containerless installation may still need the very same tag.
    print('Retaining Docker image references (shared cache).')
    if dry == '1':
        print('dry-run: verified containers:', *containers, 'networks:', *networks)
        if keep == '0':
            print('dry-run: verified volumes:', *volumes, 'command:', cli, 'installation:', root)
            if retained:
                print('dry-run: preserving backups at', backups)
        return
    def check_instance():
        require(identity(root) == instance['root'] and fingerprint(receipt) == receipt_stamp
                and fingerprint(compose) == saved['compose'] and fingerprint(marker) == saved['marker']
                and fingerprint(overlay) == saved['overlay'],
                'installation changed during cleanup')
    for service in services:
        if service not in containers:
            continue
        cid = containers[service]
        require(owned_container(cid)[0] == service, cid)
        check_instance()
        docker('stop', cid)
        require(owned_container(cid)[0] == service, cid)
        check_instance()
        docker('rm', cid)
    require(not listed('container'), 'containers remain')
    container_ids.clear()
    for kind, keys in [('network', networks), ('volume', volumes)]:
        if kind == 'volume' and keep == '1':
            return
        for key, stamp in keys.items():
            references(kind, key)
            require(resource(kind, key) == stamp, key)
            check_instance()
            docker(kind, 'rm', key)
        require(not listed(kind), kind + 's remain')
    validate_root()
    require(identity(root) == instance['root'] and bundle_files() == files, directory)
    require(cli_files(saved) == (cli, records), 'CLI ownership changed')
    check_instance()
    remove_file(cli)
    for path in records:
        require(identity(path) == saved['records'][str(path)] and state_bytes(path) == os.fsencode(directory + '\n'), path)
        remove_file(path)
    for path, stamp in files.items():
        require(fingerprint(path) == stamp, path)
        path.unlink()
    require(identity(source.parent) == instance['scripts'], source.parent)
    source.parent.rmdir()
    require(identity(root) == instance['root'], directory)
    if retained:
        require(backups.resolve() == backups and identity(backups) == retained
                and list(root.iterdir()) == [backups], 'unexpected remaining files')
        print('Verified instance resources removed. Backups and their parent directory retained at:', backups)
        return
    root.rmdir()
    require(not os.path.lexists(root), directory)

try:
    validate_root()
    engine = docker('info', '--format', '{{.ID}}').strip()
    require(engine and engine != '<no value>', 'Docker daemon')
    instance = dict(directory=directory, root=identity(root), scripts=identity(source.parent),
                    project=project, engine=engine, filename=filename)
    declared = json.loads(docker('compose', '--project-name', project, '--project-directory',
                                 directory, '-f', str(compose), 'config', '--format', 'json'))
    require(declared['name'] == project and 'easyshell-server' in declared['services']
            and set(declared['services']) <= set(services)
            and all(s == spec['container_name'] for s, spec in declared['services'].items()), 'Compose project')
    saved = None
    resume = os.getenv('EASHELL_RESUME_BUNDLE', '') if mode == 'prepare' else ''
    scratch = None
    owner = None
    configurations = {str(compose)}
    observed = set()
    handover = set()
    if os.path.lexists(receipt):
        saved = json.loads(regular(receipt).read_text())
        require(all(saved[k] == v for k, v in instance.items()), 'installation identity')
        require(saved['phase'] == 'installed' or (saved['phase'] == 'pending' and mode in ('prepare', 'stage', 'record')),
                'unfinished installation; rerun install')
        require(not resume or saved['phase'] == 'pending', 'pending installation')
        owner = saved['owner']
        require(re.fullmatch('[a-f0-9]{48}', owner) and saved['overlay'] == fingerprint(overlay)
                and json.loads(overlay.read_text()) == owner_config(owner), 'instance labels')
        base = str(compose) + ',' + str(overlay)
        configurations = {base, *saved['configurations']}
        if mode in ('update', 'lifecycle'):
            require(saved['compose'] == fingerprint(compose) and saved['marker'] == fingerprint(marker),
                    'changed installation')
        if mode == 'update':
            cli_files(saved)
    else:
        require(mode in ('prepare', 'update', 'lifecycle', 'legacy') and not os.path.lexists(overlay),
                'missing ownership receipt')
        base = str(compose)
        if os.path.lexists(legacy):
            prior = json.loads(regular(legacy).read_text())
            require(mode != 'prepare' and all(prior[k] == v for k, v in instance.items()), 'legacy update identity')
            configurations.update(prior['configurations'])
    if mode == 'stage':
        staged = regular(Path(override))
        require(saved['phase'] == 'pending' and saved['cli'] == target and not os.path.lexists(target)
                and staged.parent == Path(target).parent and staged.read_bytes() == source.read_bytes(), 'pending CLI')
        write_receipt(dict(saved, command=fingerprint(staged), records=state_files(), marker=fingerprint(marker)))
        sys.exit(0)
    if override:
        require(mode in ('record', 'legacy') and ',' not in override and fingerprint(Path(override))[2] == digest,
                'changed generated override')
        configurations.add(base + ',' + override)
        # The guarded updater forwards missing clock fields via -f -.
        configurations.add(base + ',' + override + ',-')
    container_ids = listed('container')
    containers, mounted, attached = {}, set(), set()
    for cid in container_ids:
        service, item = owned_container(cid)
        observed.add(item['Config']['Labels'][prefix + 'project.config_files'])
        require(service not in containers, service)
        containers[service] = cid
        spec = declared['services'][service]
        expected = {declared['volumes'][m['source']]['name']: m['target']
                    for m in spec.get('volumes', []) if m['type'] == 'volume'}
        actual = {m['Name']: m['Destination'] for m in item['Mounts'] if m['Type'] == 'volume'}
        if (service == 'easyshell-db-user' and '/var/lib/mysql' in actual.values()
                and (resume or saved is None and mode in ('legacy', 'update', 'lifecycle'))):
            scratch = implicit_mysql_volume(item, actual)
            del actual[scratch]
        if mode == 'legacy' or (mode in ('update', 'lifecycle') and saved is None):
            # The refreshed bundle may introduce new mounts for a future
            # recreation. The updater used the old project's Compose file.
            require(actual.items() <= expected.items(), 'legacy volume bindings for ' + service)
        else:
            require(expected == actual, 'volume bindings for ' + service)
        mounted.update(actual)
        allowed = {declared['networks'][name]['name'] for name in spec['networks']}
        for name, binding in item['NetworkSettings']['Networks'].items():
            require(name in allowed, 'network binding for ' + service)
            attached.add(binding['NetworkID'])
    networks = {key: resource('network', key) for key in listed('network')}
    volumes = {key: resource('volume', key) for key in listed('volume')}
    require(attached - {''} <= set(networks) and mounted <= set(volumes), 'unbound resources')
    if saved and saved['phase'] == 'installed':
        require(volumes == saved['volumes'], 'volume identities')
    if mode in ('prepare', 'update', 'lifecycle', 'legacy'):
        if saved is None and mode != 'prepare':
            # Legacy roots can continue to use the guarded updater, but cannot
            # acquire deletion rights from labels or a version marker alone.
            require('easyshell-server' in containers and set(volumes) == mounted
                    and set(networks) <= attached, 'unverified legacy installation')
        check_names()
        for kind, keys in [('network', networks), ('volume', volumes)]:
            for key in keys:
                references(kind, key)
        if mode == 'prepare':
            prepare()
        elif mode == 'legacy' or handover:
            # Only remember exact updater inputs for subsequent non-delete
            # actions. This file is never accepted as uninstall permission.
            require(saved is None and (override or handover), 'legacy provenance')
            write_receipt(dict(instance, configurations=sorted(observed)), legacy)
    elif mode == 'record':
        record()
    elif mode == 'remove':
        remove()
    else:
        sys.exit(1)
except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.CalledProcessError) as error:
    sys.exit('Instance resource check or operation failed: ' + str(error))
PY
}

handle_uninstall() {
  if ((!DRY_RUN && !KEEP_DATA)) && ! confirm_full_uninstall; then
    say "已取消。" "Cancelled."
    return 0
  fi
  if ! instance_resources remove "$(cli_target)"; then
    say "卸载未完成；请核对保留的资源。" "Uninstall incomplete; review retained resources before retrying." >&2
    return 1
  fi
  if ((DRY_RUN)); then
    say_plan
  elif ((KEEP_DATA)); then
    say "已删除已核实的容器和网络，保留数据和安装目录。" "Verified containers and networks removed; data and installation retained."
  elif [[ -d "$ROOT/backups" ]]; then
    say "保留备份目录和共享镜像。" "Backup directory and shared Docker images retained."
  else
    say "已删除此实例和安装目录；保留共享镜像。" "Instance and installation directory removed; shared Docker images retained."
  fi
}

# ---------- main ----------

if [[ "${EASHELL_INSTALLER_NO_MAIN:-0}" == "1" ]]; then
  if [[ "${BASH_SOURCE[0]}" != "$0" ]]; then return 0; fi
  exit 0
fi

parse_args "$@"
if ((!PRINT_OS)) && banner_enabled; then banner; fi
if ((BUILD)); then
  [[ -f "$ROOT/docker-compose.build.yml" ]] || die "缺少 docker-compose.build.yml。" "docker-compose.build.yml is missing."
  COMPOSE_FILE="docker-compose.build.yml"
  COMPOSE_FILES=(-f "$ROOT/$COMPOSE_FILE")
fi
detect_os
if ((PRINT_OS)); then print_os; exit 0; fi
if [[ "$ACTION" != uninstall ]]; then
  ensure_base_commands
  install_docker
  require_commands
fi
check_docker
choose_action
if ((KEEP_DATA || ASSUME_YES)) && [[ "$ACTION" != "uninstall" ]]; then
  die "--keep-data 和 --yes 仅用于 uninstall。" "--keep-data and --yes are only valid with uninstall."
fi

if [[ "$INSTANCE_FOUND" == "0" && "$ACTION" != "install" ]]; then
  die "未找到 EasyShell 安装。请先运行 install，或用 --dir 指定现有安装目录。" \
       "No EasyShell installation found. Run install first or pass --dir <install-dir>."
fi

case "$ACTION" in
  start|stop|restart|logs|url|token)
    [[ -f "$ROOT/.env" ]] || die "未找到 EasyShell 安装（缺少 $ROOT/.env）。" "No EasyShell installation found (missing $ROOT/.env)."
    lifecycle_action "$ACTION"
    exit 0 ;;
esac

if [[ "$ACTION" == "install" || "$ACTION" == "update" ]]; then
  select_install_version
elif [[ -n "$PRODUCT_VERSION" ]]; then
  validate_product_version
  export EASHELL_VERSION="$PRODUCT_VERSION"
fi
if ((BUILD)) && [[ "$ACTION" != "install" ]]; then
  die "--build 仅用于全新安装。" "--build is only valid for a fresh install."
fi

if [[ "$ACTION" == "status" || "$ACTION" == "uninstall" ]]; then
  [[ -f "$ROOT/.env" ]] \
    || die "未找到 EasyShell 安装（已查找 --dir、当前目录、$STATE_FILE、Docker Compose 标签和 ~/easyshell）。" \
         "No EasyShell installation found (checked --dir, the current directory, $STATE_FILE, Docker Compose labels and ~/easyshell)."
  case "$ACTION" in
    status)
      PROJECT="$(project_from_labels || true)"
      status_port=$(env_get SERVER_PORT); status_port=${status_port:-18080}
      status_port=$(port_only "$status_port")
      status_version=$(old_version || echo "${PRODUCT_VERSION:-unknown}")
      printf 'directory=%s\nproject=%s\nversion=%s\n' "$ROOT" "$(project_name)" "$status_version"
      active_compose ps || true
      curl -fsS "http://127.0.0.1:${status_port}/actuator/health" 2>/dev/null || true
      echo ;;
    uninstall)
      handle_uninstall ;;
  esac
  exit 0
fi

if [[ ! -f "$ROOT/docker-compose.yml" ]]; then
  remote_bundle
fi

case "$ACTION" in
  install) fresh_install ;;
  update) update_install ;;
  *) die "未知动作：$ACTION" "Unknown action: $ACTION" ;;
esac
