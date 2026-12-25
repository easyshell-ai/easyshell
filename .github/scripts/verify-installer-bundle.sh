#!/usr/bin/env bash
# Run only on a disposable hosted runner. Exercise the archive, not the checkout.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
assets=${1:?missing asset directory}
version=${2:?missing version}
work=$(mktemp -d "$RUNNER_TEMP/install-smoke.XXXXXXXX")
export HOME="$work/home" XDG_STATE_HOME="$work/state" EASHELL_CLI_TARGET="$work/bin/easyshell"
mkdir -p "$HOME" "$work/bin"
cd "$assets"
sha256sum -c SHA256SUMS
tar -xzf easyshell-deploy.tar.gz -C "$HOME"
root="$HOME/easyshell"
cmp install.sh "$root/install.sh"
[[ $(cat "$root/VERSION") == "$version" ]]
cd "$HOME"
bash "$root/install.sh" install
"$EASHELL_CLI_TARGET" status
"$EASHELL_CLI_TARGET" token | grep -q .
curl -fsS http://127.0.0.1:18880/api/v1/setup/status |
  python3 -c 'import json,sys; r=json.load(sys.stdin); assert r["code"] == 200 and r["data"]["initialized"] is False'
python3 - "$root" <<'PY'
import json, pathlib, subprocess, sys
root = pathlib.Path(sys.argv[1])
proof = json.loads((root / 'verified-release-set.json').read_text())
assert json.loads((root / '.easyshell-ownership.json').read_text())['phase'] == 'installed'
for component, image in proof['images'].items():
    ref = 'laolupaojiao/easyshell-' + component
    repo = json.loads(subprocess.check_output(['docker', 'image', 'inspect', ref + ':' + proof['version']]))[0]
    assert ref + '@' + image['digest'] in repo['RepoDigests']
PY
"$EASHELL_CLI_TARGET" uninstall --dry-run
"$EASHELL_CLI_TARGET" uninstall --yes
[[ ! -e "$root" && ! -e "$EASHELL_CLI_TARGET" ]]
