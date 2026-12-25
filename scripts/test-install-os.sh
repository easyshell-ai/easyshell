#!/usr/bin/env bash
# Installer OS/detection and fallback-path checks. No network or real package
# manager is used by the default run. Set EASHELL_TEST_OS_MATRIX=1 to also run
# --print-os inside real distribution containers (requires Docker and network).
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
real_path=$PATH
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-installer-test.XXXXXX")
work=$(realpath "$work")
export HOME="$work/home" XDG_STATE_HOME="$work/home/state"
mkdir -p "$HOME"
trap 'rm -rf -- "$work"' EXIT

fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

bash -n "$root/install.sh"
if command -v shellcheck >/dev/null 2>&1; then
  shellcheck -S warning "$root/install.sh"
fi
printf 'PASS syntax and shellcheck\n'
grep -q 'At least 2GB RAM is required' "$root/install.sh" && fail 'hard 2GB RAM gate returned'
grep -q 'adapt_resources_env' "$root/install.sh" || fail 'CPU limit adaptation missing'
grep -q 'Next steps' "$root/install.sh" || fail 'setup guidance missing'
grep -q 'easyshell token' "$root/install.sh" || fail 'setup token reminder missing'
printf 'PASS advisory RAM, CPU and setup guidance contract\n'

# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"

banner | grep -qx '| ____|__ _ ___ _   _/ ___|| |__   ___| | |' \
  || fail 'banner logo is malformed'
banner | grep -q 'self-hosted AI operations workspace' || fail 'banner tagline missing'
for action in install update start restart auto; do
  REQUESTED_ACTION=$action banner_enabled || fail "banner missing for $action"
done
for action in status uninstall stop logs url token; do
  if REQUESTED_ACTION=$action banner_enabled; then fail "banner shown for $action"; fi
done
if EASHELL_NO_BANNER=1 REQUESTED_ACTION=install banner_enabled; then fail 'banner suppression ignored'; fi
grep -q 'export EASHELL_NO_BANNER=1' "$root/install.sh" || fail 'bundle re-exec does not suppress the banner'
printf 'PASS single banner and command gating\n'

parse_args uninstall --keep-data --yes
[[ "$ACTION" == uninstall && "$KEEP_DATA" == 1 && "$ASSUME_YES" == 1 ]] \
  || fail 'uninstall flags were not parsed'
grep -q 'force-recreate easyshell-code-sandbox' "$root/install.sh" || fail 'start does not reset the sandbox container'
printf 'PASS uninstall flags and sandbox restart\n'

test_plan() {
  local family=$1 id=$2 codename=$3 ubuntu_codename=$4 expected=$5 actual
  OS_FAMILY=$family
  OS_ID=$id
  OS_CODENAME=$codename
  OS_UBUNTU_CODENAME=$ubuntu_codename
  actual=$(docker_install_plan)
  [[ "$actual" == *"$expected"* ]] || fail "plan for $id: expected '$expected' in '$actual'"
}

test_plan debian ubuntu noble noble 'ubuntu/noble'
test_plan debian debian bookworm '' 'debian/bookworm'
test_plan debian linuxmint vera '' 'get.docker.com'
test_plan rhel rocky 9 '' 'centos'
test_plan rhel fedora 43 '' 'fedora'
test_plan rhel amzn 2023 '' 'distro docker'
test_plan suse opensuse-leap 15.6 '' 'zypper'
test_plan alpine alpine 3.22 '' 'apk'
test_plan arch arch rolling '' 'pacman'
test_plan generic unknown '' '' 'unsupported'
[[ $(port_only 127.0.0.1:18880) == 18880 ]] || fail 'port_only: host:port'
[[ $(port_only 18080) == 18080 ]] || fail 'port_only: plain port'
printf 'PASS Docker install plan matrix\n'

saved_root=$ROOT
ROOT=$work/cpu-root
mkdir -p "$ROOT"
printf 'EASYSHELL_CODE_CPUS=2.0\nEASYSHELL_SERVER_CPUS=2.0\nEASYSHELL_WEB_CPUS=0.5\n' > "$ROOT/.env"
nproc() { echo 1; }
adapt_resources_env
grep -qx 'EASYSHELL_CODE_CPUS=1' "$ROOT/.env" || fail 'CPU cap: sandbox'
grep -qx 'EASYSHELL_SERVER_CPUS=1' "$ROOT/.env" || fail 'CPU cap: server'
grep -qx 'EASYSHELL_WEB_CPUS=0.5' "$ROOT/.env" || fail 'CPU cap: web'
printf 'EASYSHELL_CODE_CPUS=2.0\nEASYSHELL_SERVER_CPUS=2.0\nEASYSHELL_WEB_CPUS=0.5\n' > "$ROOT/.env"
nproc() { echo 4; }
adapt_resources_env
grep -qx 'EASYSHELL_CODE_CPUS=2' "$ROOT/.env" || fail 'CPU cap: multi-CPU sandbox'
grep -qx 'EASYSHELL_SERVER_CPUS=2' "$ROOT/.env" || fail 'CPU cap: multi-CPU server'
unset -f nproc
printf 'EASYSHELL_CODE_CPUS=2.0\nEASYSHELL_SERVER_CPUS=2.0\nEASYSHELL_WEB_CPUS=0.5\nJAVA_OPTS=-Xms256m -Xmx1g -XX:+ExitOnOutOfMemoryError\nEASHELL_SERVER_MEMORY=2g\nEASHELL_CODE_MEMORY=2g\nEASHELL_CODE_CONCURRENCY=2\nEASHELL_CODE_QUEUE=8\n' > "$ROOT/.env"
nproc() { echo 1; }
awk() { echo 1048576; }
adapt_resources_env
grep -qx 'JAVA_OPTS=-Xms128m -Xmx512m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError' "$ROOT/.env" || fail 'low memory: JVM heap'
grep -qx 'EASHELL_SERVER_MEMORY=1g' "$ROOT/.env" || fail 'low memory: server limit'
grep -qx 'EASHELL_CODE_MEMORY=1g' "$ROOT/.env" || fail 'low memory: sandbox limit'
grep -qx 'EASYSHELL_SERVER_HEALTH_START=600s' "$ROOT/.env" || fail 'low memory: server health start'
[[ $HEALTH_TIMEOUT == 900 ]] || fail 'low memory: health timeout'
unset -f nproc awk
ROOT=$saved_root
printf 'PASS CPU and low-memory adaptation\n'

(
  compose() {
    printf '{"services":{"easyshell-server":{"environment":{"EASYSHELL_STORAGE_OFFSET":"%s"}}}}\n' \
      "${EASYSHELL_STORAGE_OFFSET-$saved_offset}"
  }
  unset EASYSHELL_STORAGE_OFFSET
  for saved_offset in '' '-14:00' '+14:01' '-00:00' 'Asia/Shanghai' '+08:00\n'; do
    if check_112_clock; then fail 'unsafe legacy storage clock accepted'; fi
  done
  saved_offset='+08:00'
  check_112_clock || fail 'persistent legacy clock rejected'
  if EASYSHELL_STORAGE_OFFSET=+00:00 check_112_clock; then fail 'temporary clock conflict accepted'; fi
)
printf 'PASS legacy database clock checked before maintenance\n'

EASHELL_CLI_TARGET="$work/easyshell"
install_cli
[[ -x "$EASHELL_CLI_TARGET" ]] || fail 'easyshell CLI was not installed'
mkdir -p "$work/cli-root"
printf 'EASHELL_VERSION=2.0.2\n' > "$work/cli-root/.env"
cat > "$work/cli-root/install.sh" <<'MOCK'
#!/bin/sh
printf '%s|%s\n' "$*" "${EASHELL_LOG_SERVICE:-}" >> "$MOCK_CLI_LOG"
MOCK
chmod +x "$work/cli-root/install.sh"
export MOCK_CLI_LOG="$work/cli-calls"
"$EASHELL_CLI_TARGET" --help | grep -q 'EasyShell command line interface' || fail 'CLI help'
EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" --version | grep -qx 'easyshell 2.0.2' || fail 'CLI version'
"$EASHELL_CLI_TARGET" --completions bash | grep -q '_easyshell' || fail 'CLI completion'
if "$EASHELL_CLI_TARGET" no-such-command >/dev/null 2>&1; then fail 'CLI unknown command returned success'; fi
EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" start
EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" logs easyshell-server
EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" upgrade --maintenance-confirmed
if EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" uninstall --yes 2>/dev/null; then fail 'CLI delegated to old installer'; fi
python3 -I - "$work/cli-root" <<'PY'
import hashlib, json, sys
from pathlib import Path
root = Path(sys.argv[1])
script = root / 'install.sh'
stamp = [script.stat().st_dev, script.stat().st_ino, hashlib.sha256(script.read_bytes()).hexdigest()]
(root / '.easyshell-ownership.json').write_text(json.dumps({'phase': 'installed', 'directory': str(root), 'files': {'install.sh': stamp}}))
PY
EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" uninstall --keep-data --yes
printf '\n' >> "$work/cli-root/install.sh"
if EASHELL_DIR="$work/cli-root" "$EASHELL_CLI_TARGET" uninstall --yes 2>/dev/null; then fail 'CLI delegated to changed installer'; fi
ln -s "$work/cli-root" "$work/alias"
if EASHELL_DIR="$work/alias" "$EASHELL_CLI_TARGET" uninstall --yes 2>/dev/null; then fail 'CLI followed a symlink'; fi
[[ $(wc -l < "$MOCK_CLI_LOG") -eq 4 ]] || fail 'unexpected CLI delegation'
grep -q '^start|' "$MOCK_CLI_LOG" || fail 'CLI start delegation'
grep -q '^logs|easyshell-server$' "$MOCK_CLI_LOG" || fail 'CLI logs delegation'
grep -q '^update --maintenance-confirmed|' "$MOCK_CLI_LOG" || fail 'CLI upgrade alias'
grep -q '^uninstall --keep-data --yes|' "$MOCK_CLI_LOG" || fail 'CLI uninstall flags delegation'
unset EASHELL_CLI_TARGET MOCK_CLI_LOG
printf 'PASS easyshell CLI help/version/completion/delegation\n'

# Exercise the Debian and RHEL command paths with mocked package managers.
mkdir -p "$work/bin" "$work/state"
cat > "$work/bin/apt-get" <<'MOCK'
#!/usr/bin/env bash
printf 'apt-get %s\n' "$*" >> "$MOCK_LOG"
if [[ -n "${MOCK_FAIL:-}" && "$*" == *"$MOCK_FAIL"* ]]; then exit 100; fi
if [[ "$*" == *docker* ]]; then
  touch "$MOCK_STATE/docker"
  cp "$MOCK_BIN/docker-mock" "$MOCK_BIN/docker"
  chmod +x "$MOCK_BIN/docker"
fi
exit 0
MOCK
cat > "$work/bin/dnf" <<'MOCK'
#!/usr/bin/env bash
printf 'dnf %s\n' "$*" >> "$MOCK_LOG"
if [[ -n "${MOCK_FAIL:-}" && "$*" == *"$MOCK_FAIL"* ]]; then exit 100; fi
if [[ "$*" == *docker* ]]; then
  touch "$MOCK_STATE/docker"
  cp "$MOCK_BIN/docker-mock" "$MOCK_BIN/docker"
  chmod +x "$MOCK_BIN/docker"
fi
exit 0
MOCK
cat > "$work/bin/yum" <<'MOCK'
#!/usr/bin/env bash
printf 'yum %s\n' "$*" >> "$MOCK_LOG"
if [[ -n "${MOCK_FAIL:-}" && "$*" == *"$MOCK_FAIL"* ]]; then exit 100; fi
if [[ "$*" == *docker* ]]; then
  touch "$MOCK_STATE/docker"
  cp "$MOCK_BIN/docker-mock" "$MOCK_BIN/docker"
  chmod +x "$MOCK_BIN/docker"
fi
exit 0
MOCK
cat > "$work/bin/dpkg" <<'MOCK'
#!/usr/bin/env bash
printf 'amd64\n'
MOCK
cat > "$work/bin/install" <<'MOCK'
#!/usr/bin/env bash
printf 'install %s\n' "$*" >> "$MOCK_LOG"
exit 0
MOCK
cat > "$work/bin/tee" <<'MOCK'
#!/usr/bin/env bash
cat >/dev/null
exit 0
MOCK
cat > "$work/bin/sudo" <<'MOCK'
#!/usr/bin/env bash
exec "$@"
MOCK
cat > "$work/bin/curl" <<'MOCK'
#!/usr/bin/env bash
printf 'curl %s\n' "$*" >> "$MOCK_LOG"
out=
previous=
for arg in "$@"; do
  [[ "$previous" == -o ]] && out=$arg
  previous=$arg
done
case "$*" in
  *download.docker.com*\/gpg*)
    [[ -n "$out" ]] && printf 'mock-gpg\n' > "$out"
    exit 0 ;;
  *docker-ce.repo*)
    [[ -n "$out" ]] && printf '[docker-ce]\nname=mock\nbaseurl=https://example.invalid\n' > "$out"
    exit 0 ;;
  *get.docker.com*)
    exit 22 ;;
esac
exit 0
MOCK
cat > "$work/bin/docker-mock" <<'MOCK'
#!/usr/bin/env bash
if [[ "$1" == compose && "$2" == version ]]; then
  [[ -f "$MOCK_STATE/docker" ]] && exit 0
  exit 1
fi
if [[ "$1" == info ]]; then exit 0; fi
if [[ "$1" == version ]]; then printf '29.0.0\n'; exit 0; fi
exit 0
MOCK
chmod +x "$work/bin/"*
for cmd in bash sh env cat grep sed awk cut tr head tail cp mv rm mkdir chmod touch sleep mktemp sha256sum; do
  source_path=$(command -v "$cmd" || true)
  [[ -n "$source_path" ]] && ln -sf "$source_path" "$work/bin/$cmd"
done
export PATH="$work/bin" MOCK_LOG="$work/log" MOCK_STATE="$work/state" MOCK_BIN="$work/bin"

reset_mock() {
  : > "$MOCK_LOG"
  rm -f "$MOCK_STATE/docker" "$work/bin/docker"
  export MOCK_FAIL=
  OS_FAMILY=debian
  OS_ID=ubuntu
  OS_CODENAME=noble
  OS_UBUNTU_CODENAME=noble
  ARCH=x86_64
  INIT_SYSTEM=none
  INSTALL_DOCKER=1
  DRY_RUN=0
  SUDO=sudo
}

reset_mock
if ! ( install_docker >/dev/null 2>&1 ); then fail "Debian primary install path"; fi
grep -q 'download.docker.com/linux/ubuntu/gpg' "$MOCK_LOG" || fail 'Debian Docker repo was not attempted'
grep -q 'docker-ce' "$MOCK_LOG" || fail 'Debian Docker CE install was not attempted'
printf 'PASS Debian Docker CE path\n'

reset_mock
MOCK_FAIL=docker-ce
if ! ( install_docker >/dev/null 2>&1 ); then fail "Debian fallback path"; fi
grep -q 'docker.io' "$MOCK_LOG" || fail 'Debian distro fallback was not attempted'
printf 'PASS Debian fallback path\n'

reset_mock
OS_FAMILY=rhel
OS_ID=rocky
OS_CODENAME=
OS_UBUNTU_CODENAME=
export MOCK_FAIL=
if ! ( install_docker >/dev/null 2>&1 ); then fail "RHEL primary install path"; fi
grep -q 'docker-ce.repo' "$MOCK_LOG" || fail 'RHEL repository file was not fetched'
grep -q 'dnf install -y docker-ce' "$MOCK_LOG" || fail 'RHEL Docker CE install was not attempted'
printf 'PASS RHEL Docker CE path\n'

reset_mock
OS_FAMILY=rhel
OS_ID=amzn
OS_CODENAME=
OS_UBUNTU_CODENAME=
if ! ( install_docker >/dev/null 2>&1 ); then fail "Amazon Linux path"; fi
grep -q 'dnf install -y docker' "$MOCK_LOG" || fail 'Amazon Linux distro package was not attempted'
printf 'PASS Amazon Linux package path\n'

if [[ "${EASHELL_TEST_OS_MATRIX:-0}" == 1 ]]; then
  PATH="$real_path"
  command -v docker >/dev/null 2>&1 || fail 'Docker is required for EASHELL_TEST_OS_MATRIX=1'
  for spec in \
    'ubuntu:22.04|debian' 'ubuntu:24.04|debian' 'debian:12|debian' 'debian:13|debian' \
    'centos:7|rhel' 'quay.io/centos/centos:stream9|rhel' 'quay.io/centos/centos:stream10|rhel' \
    'rockylinux:9|rhel' 'rockylinux:10|rhel' 'almalinux:9|rhel' 'almalinux:10|rhel' \
    'oraclelinux:9|rhel' 'oraclelinux:10|rhel' \
    'fedora:latest|rhel' 'amazonlinux:2|rhel' 'amazonlinux:2023|rhel' \
    'opensuse/leap:15.6|suse' 'opensuse/leap:16.0|suse' 'archlinux:latest|arch'; do
    image=${spec%%|*}
    expected=${spec#*|}
    docker pull -q "$image" >/dev/null 2>&1 || fail "could not pull $image"
    out=$(docker run --rm --network none -v "$root/install.sh:/install.sh:ro" --entrypoint bash "$image" /install.sh --print-os 2>/dev/null) \
      || fail "could not inspect $image"
    grep -qx "os_family=$expected" <<<"$out" || fail "$image: expected os_family=$expected"
  done
  docker pull -q alpine:3.22 >/dev/null 2>&1 || fail 'could not pull alpine:3.22'
  out=$(docker run --rm -v "$root/install.sh:/install.sh:ro" --entrypoint sh alpine:3.22 \
    -c 'apk add --no-cache bash >/dev/null 2>&1 && bash /install.sh --print-os' 2>/dev/null) \
    || fail 'could not inspect alpine:3.22'
  grep -qx 'os_family=alpine' <<<"$out" || fail 'alpine: expected os_family=alpine'
  printf 'PASS real distribution detection matrix\n'
fi

printf 'ALL INSTALLER TESTS PASSED\n'
