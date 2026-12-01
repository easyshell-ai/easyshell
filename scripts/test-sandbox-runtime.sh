#!/usr/bin/env bash
# Release gate: build the real Lite sandbox image and run its full
# JS/Python/thread policy probes once. Runtime starts use EASHELL_SANDBOX_DEEP_CHECKS=0.
set -Eeuo pipefail
umask 077

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
image="${EASHELL_SANDBOX_TEST_IMAGE:-easyshell-sandbox-runtime-test:local}"
name=easyshell-sandbox-runtime-test
secrets=easyshell-sandbox-runtime-secrets
state=easyshell-sandbox-runtime-state

cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  docker volume rm "$secrets" "$state" >/dev/null 2>&1 || true
}
trap cleanup EXIT

if [[ -z "${EASHELL_SANDBOX_TEST_IMAGE:-}" ]]; then
  docker build -t "$image" -f "$root/easyshell-code-worker/lite/Dockerfile" "$root/easyshell-code-worker" >/dev/null
fi
docker volume create "$secrets" >/dev/null
docker volume create "$state" >/dev/null
docker run --rm --user 0 --entrypoint sh -v "$secrets:/secrets" "$image" -c \
  'printf "%s" AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA > /secrets/code-sandbox-key && chown 65532:65532 /secrets/code-sandbox-key && chmod 400 /secrets/code-sandbox-key'

docker run -d --name "$name" \
  --user 65532:65532 --cap-drop ALL --security-opt no-new-privileges:true \
  --read-only --tmpfs /tmp:rw,noexec,nosuid,nodev,size=128m,uid=65532,gid=65532,mode=0700 \
  --pids-limit 256 \
  -e EASHELL_SANDBOX_DEEP_CHECKS=1 \
  -e EASHELL_SANDBOX_KEY_FILE=/run/secrets/code-sandbox-key \
  -v "$secrets:/run/secrets:ro" -v "$state:/var/lib/easyshell-code" \
  "$image" >/dev/null

healthy=0
for _ in $(seq 1 120); do
  status=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$name" 2>/dev/null || true)
  if [[ "$status" == "healthy" ]]; then healthy=1; break; fi
  if [[ "$status" == "exited" || "$status" == "unhealthy" ]]; then break; fi
  sleep 2
done
if (( ! healthy )); then
  docker logs --tail=200 "$name" >&2 || true
  exit 1
fi
printf 'PASS sandbox runtime deep probes\n'
