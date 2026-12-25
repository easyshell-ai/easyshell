#!/usr/bin/env bash
# Reproduce the original failure with the checksum-verified archive on a disposable runner.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
work=$(mktemp -d "$RUNNER_TEMP/resume.XXXXXXXX")
export HOME="$work/home" XDG_STATE_HOME="$work/state" EASHELL_CLI_TARGET="$work/bin/easyshell"
mkdir -p "$HOME" "$work/bin"
cd "$HOME"
tar xzf "$RUNNER_TEMP/original.tar.gz"
if bash easyshell/install.sh install > "$work/original.log" 2>&1; then exit 1; fi
python3 - <<'PY'
import json, pathlib
assert json.loads(pathlib.Path('easyshell/.easyshell-ownership.json').read_text())['phase'] == 'pending'
PY
client=$(docker inspect -f '{{.Id}}' easyshell-db-user)
scratch=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}' "$client")
[[ $scratch =~ ^[0-9a-f]{64}$ ]]
snapshot() {
  docker volume ls -q --filter label=com.docker.compose.project=easyshell | sort |
    xargs docker volume inspect -f '{{.Name}} {{.CreatedAt}}'
  docker inspect -f '{{.Name}} {{.Id}}' easyshell-{mysql,redis,server,web,code-sandbox}
  "$EASHELL_CLI_TARGET" token | sha256sum
}
snapshot > "$work/before"
python3 -m http.server --bind 127.0.0.1 --directory "$RUNNER_TEMP/assets" 29111 &
pid=$!
trap 'kill "$pid"' EXIT
export EASHELL_RELEASE_URL=http://127.0.0.1:29111
curl --retry 3 --retry-connrefused -fsS "$EASHELL_RELEASE_URL/SHA256SUMS" -o /dev/null
# A second reference must veto recovery before removal of the stopped client.
blocker=$(docker create -v "$scratch:/probe:ro" "$(docker inspect -f '{{.Image}}' easyshell-redis)")
if bash "$RUNNER_TEMP/assets/install.sh"; then exit 1; fi
docker inspect "$client" >/dev/null
docker rm -v "$blocker"
bash "$RUNNER_TEMP/assets/install.sh"
snapshot | cmp "$work/before" -
[[ $(docker volume ls -q --filter "name=^${scratch}$") == "" ]]
"$EASHELL_CLI_TARGET" uninstall --dry-run
"$EASHELL_CLI_TARGET" uninstall --yes
