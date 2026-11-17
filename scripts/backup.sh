#!/usr/bin/env bash
set +x
set -Eeuo pipefail
source "$(dirname "$0")/backup-common.sh"
trap failure EXIT
parse_args "$@"
preflight
if ((dry_run)); then
  printf 'DRY RUN: would stop web/server/Sandbox/Redis, dump DB and archive existing state/secrets volumes; leave writers stopped.\n'
  exit 0
fi
((maintenance)) || die '--maintenance-confirmed required; fence external writers and review active/UNKNOWN work first'
stop_writers
make_backup
printf 'Writers and Redis remain stopped. Resume only after an explicit maintenance decision.\n'
