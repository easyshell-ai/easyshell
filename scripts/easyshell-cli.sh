#!/bin/sh
# EasyShell command line interface. Installed by install.sh; delegates lifecycle
# operations to the installation's install.sh so there is one implementation.
set -eu

PROGRAM=easyshell

find_dir() {
  if [ -n "${EASHELL_DIR:-}" ]; then
    [ -f "${EASHELL_DIR}/install.sh" ] || return 1
    printf '%s\n' "$EASHELL_DIR"
    return 0
  fi
  selected=''
  for file in /etc/easyshell/install-dir "${XDG_STATE_HOME:-${HOME:-/root}/.local/state}/easyshell/install-dir"; do
    if [ "${1:-}" = uninstall ] && [ -L "$file" ]; then
      return 1
    fi
    if [ -r "$file" ]; then
      candidate=$(cat "$file") || return 1
      if [ "${1:-}" = uninstall ]; then
        [ -n "$candidate" ] && [ -f "$candidate/install.sh" ] || return 1
        [ -z "$selected" ] || [ "$candidate" = "$selected" ] || return 1
        selected=$candidate
        continue
      fi
      if [ -n "$candidate" ] && [ -f "$candidate/install.sh" ]; then
        printf '%s\n' "$candidate"
        return 0
      fi
    fi
  done
  if [ "${1:-}" = uninstall ]; then
    [ -n "$selected" ] || return 1
    printf '%s\n' "$selected"
    return 0
  fi
  if command -v docker >/dev/null 2>&1; then
    for container in easyshell-server easyshell-web; do
      candidate=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container" 2>/dev/null || true)
      if [ -n "$candidate" ] && [ "$candidate" != "<no value>" ] && [ -f "$candidate/install.sh" ]; then
        printf '%s\n' "$candidate"
        return 0
      fi
    done
  fi
  return 1
}

installed_version() {
  dir=$(find_dir 2>/dev/null || true)
  if [ -n "${dir:-}" ] && [ -f "$dir/.env" ]; then
    version=$(sed -n 's/^EASHELL_VERSION=//p' "$dir/.env" | tail -1)
    version=${version#v}
    if [ -n "$version" ]; then
      printf '%s\n' "$version"
      return 0
    fi
  fi
  printf 'unknown\n'
}

usage() {
  cat <<'EOF'
DESCRIPTION
  EasyShell command line interface

USAGE
  easyshell <command> [flags]

GLOBAL FLAGS
  --help, -h                                  Show help information
  --version, -v                               Show installed version
  --completions <bash|zsh|fish|sh>            Print shell completion script

COMMANDS
  install        Install EasyShell; rerun to resume an interrupted install
  update         Back up and update to the latest 2.x release
  upgrade        Alias for update
  start          Start the stack and wait for health
  stop           Stop containers; data volumes are kept
  restart        Recreate/restart containers and wait for health
  status         Show version, containers and health
  logs [service] Follow Compose logs (optionally one service)
  url            Print the access and setup URLs
  token          Print the one-time setup token
  uninstall      Remove verified instance resources and the installation
  version        Show installed version
  help [command] Show help, optionally for one command

Run `easyshell help <command>` for command details.
EOF
}

command_help() {
  case "$1" in
    install)
      cat <<'EOF'
Usage: easyshell install [--version 2.x.y] [--dir PATH] [--install-docker]

Install EasyShell. If a previous install was interrupted, rerunning this
command reuses the partial bundle and data volumes and continues.
EOF
      ;;
    update|upgrade)
      cat <<'EOF'
Usage: easyshell update --maintenance-confirmed [--version 2.x.y]

Back up the database and volumes, then upgrade to the latest 2.x release.
The database is not reset. Confirm external writers are fenced first.
EOF
      ;;
    start)
      cat <<'EOF'
Usage: easyshell start

Start the existing stack and wait until services are healthy. The maximum
wait is EASHELL_INSTALL_WAIT seconds (default: 900).
EOF
      ;;
    stop)
      cat <<'EOF'
Usage: easyshell stop

Stop all EasyShell containers. Data volumes, .env and the installation are kept.
Use `easyshell start` to start again.
EOF
      ;;
    restart)
      cat <<'EOF'
Usage: easyshell restart

Recreate/restart the stack from the current Compose configuration and wait
for health.
EOF
      ;;
    status)
      cat <<'EOF'
Usage: easyshell status

Show the installation directory, project name, version, containers and
the server health endpoint.
EOF
      ;;
    logs)
      cat <<'EOF'
Usage: easyshell logs [service]

Follow Compose logs. With a service name (for example easyshell-server),
show only that service.
EOF
      ;;
    url)
      cat <<'EOF'
Usage: easyshell url

Print the access URL and the /setup URL.
EOF
      ;;
    token)
      cat <<'EOF'
Usage: easyshell token

Print the one-time setup token from /secrets/setup_token. The server container
must be running. The token is used only to create the first admin account.
EOF
      ;;
    uninstall)
      cat <<'EOF'
Usage: easyshell uninstall [--keep-data] [--dry-run] [--yes]

Remove verified containers, networks, data volumes (including MySQL/Redis
data), the installation directory and the matching easyshell command. Docker
images remain shared across installations. Existing backups stay in backups/
under the installation directory. Use --dry-run to check ownership.
If the installation records conflict, specify EASHELL_DIR explicitly. Missing
ownership records or incomplete cleanup require manual review and exit nonzero.

Use --keep-data to remove only containers and networks; volumes, images and
the installation remain, so `easyshell start` can bring it back. Use --yes to
skip the destructive confirmation prompt in non-interactive scripts.
EOF
      ;;
    version)
      cat <<'EOF'
Usage: easyshell version

Show the installed EasyShell version.
EOF
      ;;
    *)
      usage
      ;;
  esac
}

completions() {
  case "$1" in
    bash)
      cat <<'EOF'
_easyshell() {
  local cur="${COMP_WORDS[COMP_CWORD]}"
  COMPREPLY=( $(compgen -W "install update upgrade start stop restart status logs url token uninstall version help" -- "$cur") )
}
complete -F _easyshell easyshell
EOF
      ;;
    zsh)
      cat <<'EOF'
#compdef easyshell
_easyshell() {
  local -a commands
  commands=(
    'install:Install or resume'
    'update:Back up and update'
    'upgrade:Alias for update'
    'start:Start and wait for health'
    'stop:Stop containers'
    'restart:Recreate/restart and wait'
    'status:Show status'
    'logs:Follow logs'
    'url:Print access URLs'
    'token:Print setup token'
    'uninstall:Remove verified instance resources'
    'version:Show version'
    'help:Show help'
  )
  _describe 'command' commands
}
compdef _easyshell easyshell
EOF
      ;;
    fish)
      cat <<'EOF'
complete -c easyshell -f -a "install update upgrade start stop restart status logs url token uninstall version help"
EOF
      ;;
    sh)
      cat <<'EOF'
# EasyShell commands: install update upgrade start stop restart status logs url token uninstall version help
EOF
      ;;
    *)
      printf 'unsupported shell: %s (expected bash, zsh, fish or sh)\n' "$1" >&2
      exit 2
      ;;
  esac
}

run_installer() {
  dir=$(find_dir "$1" 2>/dev/null || true)
  if [ "$1" = uninstall ]; then
    if [ -z "$dir" ] || [ -L "$dir/install.sh" ] || [ "$(cd -P -- "$dir" && pwd -P)" != "$dir" ] \
        || [ ! -f "$dir/.easyshell-ownership.json" ] || [ -L "$dir/.easyshell-ownership.json" ]; then
      printf 'Cannot verify installation directory. Check EASHELL_DIR and installation records.\n' >&2
      exit 1
    fi
    # Do not delegate a destructive command to an old or replaced installer.
    python3 -I - "$dir" <<'PY'
from pathlib import Path
import hashlib, json, sys
root = Path(sys.argv[1])
saved = json.loads((root / '.easyshell-ownership.json').read_text())
script = root / 'install.sh'
st = script.stat()
stamp = [st.st_dev, st.st_ino, hashlib.sha256(script.read_bytes()).hexdigest()]
if not isinstance(saved, dict) or saved.get('phase') != 'installed':
    sys.exit('Incomplete installation; review installation records before uninstalling.')
if (saved.get('directory') != str(root) or not isinstance(saved.get('files'), dict)
        or saved['files'].get('install.sh') != stamp):
    sys.exit('Unverified installer; review installation records.')
PY
    export EASHELL_UNINSTALL_DIR="$dir"
    export EASHELL_UNINSTALL_COMMAND="$0"
  fi
  if [ -z "${dir:-}" ]; then
    printf 'EasyShell installation not found. Run the installer first:\n' >&2
    printf '  curl -fsSL https://easyshell.ai/install.sh | bash\n' >&2
    exit 1
  fi
  exec bash "$dir/install.sh" "$@"
}

case "${1:-}" in
  ""|-h|--help|help)
    if [ "${2:-}" != "" ] && { [ "$1" = "help" ] || [ "$1" = "--help" ] || [ "$1" = "-h" ]; }; then
      command_help "$2"
    else
      usage
    fi
    exit 0
    ;;
  -v|--version|version)
    printf '%s %s\n' "$PROGRAM" "$(installed_version)"
    exit 0
    ;;
  --completions|completion)
    shift
    [ "$#" -gt 0 ] || { printf 'missing shell for --completions\n' >&2; exit 2; }
    completions "$1"
    exit 0
    ;;
  --completions=*)
    completions "${1#--completions=}"
    exit 0
    ;;
  upgrade)
    shift
    if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then command_help update; exit 0; fi
    run_installer update "$@"
    ;;
  install|update|start|stop|restart|status|url|token|uninstall)
    command=$1
    shift
    if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then command_help "$command"; exit 0; fi
    run_installer "$command" "$@"
    ;;
  logs)
    shift
    if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then command_help logs; exit 0; fi
    if [ "$#" -gt 0 ]; then
      EASHELL_LOG_SERVICE=$1
      export EASHELL_LOG_SERVICE
    fi
    run_installer logs
    ;;
  *)
    printf 'unknown command: %s\n\n' "$1" >&2
    usage >&2
    exit 2
    ;;
esac
