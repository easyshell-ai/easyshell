#!/bin/sh
# Isolated secret provisioning regression; never prints generated values.
set -eu
case "$(id -u)" in 0) ;; *) echo 'requires root to verify image UID ownership' >&2; exit 1;; esac
test_dir="$(mktemp -d /tmp/opencode/sandbox-secrets-test.XXXXXX)"
EASYSHELL_SECRETS_DIR="$test_dir/app" EASYSHELL_SANDBOX_SECRETS_DIR="$test_dir/sandbox" sh scripts/init-secrets.sh > /dev/null
first_hash="$(sha256sum "$test_dir/sandbox/code-sandbox-key" | cut -d ' ' -f 1)"
test "$(stat -c %u "$test_dir/sandbox/code-sandbox-key")" = 65532
test "$(stat -c %a "$test_dir/sandbox/code-sandbox-key")" = 400
test "$(wc -c < "$test_dir/sandbox/code-sandbox-key")" = 32
test "$(find "$test_dir/sandbox" -type f | wc -l)" = 1
! grep -q CODE_SANDBOX "$test_dir/app/server.env"
EASYSHELL_SECRETS_DIR="$test_dir/app" EASYSHELL_SANDBOX_SECRETS_DIR="$test_dir/sandbox" sh scripts/init-secrets.sh > /dev/null
test "$first_hash" = "$(sha256sum "$test_dir/sandbox/code-sandbox-key" | cut -d ' ' -f 1)"
echo 'Sandbox secret generation, isolation and restart stability passed'
