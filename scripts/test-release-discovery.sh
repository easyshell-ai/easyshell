#!/usr/bin/env bash
# Offline test of standalone installer discovery, using synthetic GitHub release pages.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/easyshell-discovery.XXXXXX")
trap 'rm -rf -- "$work"' EXIT
export MOCK_RELEASE_PAGES="$work"
# shellcheck disable=SC1091
EASHELL_INSTALLER_NO_MAIN=1 source "$root/install.sh"

cat > "$work/curl" <<'MOCK'
#!/usr/bin/env bash
url=${!#}
case "$url" in
  https://api.github.com/repos/easyshell-ai/easyshell/releases\?per_page=100\&page=*)
    cat "$MOCK_RELEASE_PAGES/${url##*=}.json" ;;
  *) exit 1 ;;
esac
MOCK
chmod +x "$work/curl"
export PATH="$work:$PATH"

python3 - "$work" <<'PY'
import json, sys
from pathlib import Path

def entry(tag, *, draft=False, prerelease=False, incomplete=False):
    return {"tag_name": tag, "draft": draft, "prerelease": prerelease, "assets": [
        {"name": "easyshell-deploy.tar.gz", "state": "uploaded"},
        {"name": "SHA256SUMS", "state": "starter" if incomplete else "uploaded"},
    ]}

root = Path(sys.argv[1])
page = [entry("v2.0.3"), entry("v2.1.9"), entry("v2.99.0", draft=True),
        entry("v2.98.0", prerelease=True), entry("v2.97.0", incomplete=True), entry("v3.0.0")]
(root / "1.json").write_text(json.dumps(page + [entry("v1.0.0")] * 94))
(root / "2.json").write_text(json.dumps([entry("v2.1.10"), entry("v2.0.10")]))
PY

[[ $(resolve_latest_2x_version) == 2.1.10 ]]

check_selection() (
  export ACTION="$1" BUNDLED_VERSION=2.0.3
  PRODUCT_VERSION="$2"
  select_install_version
  [[ "$PRODUCT_VERSION" == "$3" ]]
)
check_selection install '' 2.0.3
check_selection update '' 2.1.10
check_selection update 2.0.2 2.0.2
rm -- "$work/2.json"
if (resolve_latest_2x_version) > "$work/output" 2>&1; then
  echo 'discovery unexpectedly selected an older version after pagination failed' >&2
  exit 1
fi
printf 'PASS automatic release discovery orders complete stable versions numerically across pages\n'
