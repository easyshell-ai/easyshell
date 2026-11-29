#!/bin/sh
# Server entrypoint: picks up the generated secrets, prepares writable volumes, then drops
# from root to the unprivileged application user before starting the JVM.
#
# Values that are already present in the environment (set by the operator through .env or
# `docker run -e`) always win; only empty ones are filled from the secrets volume.
set -eu

SECRETS_ENV="${EASYSHELL_SECRETS_FILE:-/secrets/server.env}"

if [ -r "$SECRETS_ENV" ]; then
  while IFS='=' read -r key value; do
    case "$key" in
      ''|\#*) continue ;;
    esac
    eval "current=\${$key:-}"
    if [ -z "$current" ]; then
      export "$key=$value"
      echo "entrypoint: $key loaded from the generated secrets"
    fi
  done < "$SECRETS_ENV"
fi

if [ "$(id -u)" = "0" ]; then
  # Named volumes may have been created by an older root-run image; fix ownership before
  # dropping privileges. Only the application's own directories are touched.
  mkdir -p /var/lib/easyshell/chat-attachments /var/lib/easyshell/security-reports \
    /var/lib/easyshell/provision-runtime /opt/easyshell/agent-binaries
  # A named volume is not refreshed by a new image. Copy the release artifacts from
  # the read-only image path so upgrades actually publish the new Agent binaries/manifest.
  if [ -d /opt/easyshell/agent-artifacts ]; then
    cp -a /opt/easyshell/agent-artifacts/. /opt/easyshell/agent-binaries/
  fi
  # The parent /var/lib/easyshell lives on the read-only image layer. Only the
  # mounted writable children may be chowned; chown -R on the parent itself fails
  # with EROFS and prevents the server from starting.
  chown -R 10001:10001 \
    /var/lib/easyshell/chat-attachments \
    /var/lib/easyshell/security-reports \
    /var/lib/easyshell/provision-runtime \
    /opt/easyshell/agent-binaries
  chmod 700 /var/lib/easyshell/provision-runtime

  # The Sandbox key is owned by 65532 and mode 400. Copy it to a server-private file so the
  # application user can read it after setpriv without widening the shared volume.
  if [ -r /run/secrets/code-sandbox-key ]; then
    mkdir -p /run/easyshell
    cp /run/secrets/code-sandbox-key /run/easyshell/code-sandbox-key
    chown 10001:10001 /run/easyshell/code-sandbox-key
    chmod 400 /run/easyshell/code-sandbox-key
    export CODE_WORKER_API_KEY_FILE=/run/easyshell/code-sandbox-key
  fi

  if ! command -v setpriv >/dev/null 2>&1; then
    echo "entrypoint: setpriv is required to drop privileges" >&2
    exit 1
  fi
  exec setpriv --reuid=10001 --regid=10001 --clear-groups \
    java ${JAVA_OPTS:-} -jar /opt/easyshell/app.jar
fi

# shellcheck disable=SC2086
exec java ${JAVA_OPTS:-} -jar /opt/easyshell/app.jar
