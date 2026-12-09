# Appended to the selected container's startup script at render time.
set -eu
umask 077

seed_secret() {
  if [ ! -s "$1" ]; then
    # Write atomically so interrupted startup never leaves a partial key.
    tmp=$(mktemp "$1.XXXXXX")
    od -An -N "$2" -tx1 /dev/urandom | tr -d ' \n' > "$tmp"
    if [ "$(wc -c < "$tmp")" -ne "$((2 * $2))" ]; then
      rm -f "$tmp"
      echo 'RCA: could not generate a secret' >&2
      exit 1
    fi
    chmod 600 "$tmp"
    mv -f "$tmp" "$1"
  fi
}

wait_for_file() {
  remaining=300
  while [ ! -s "$1" ] || [ ! -r "$1" ]; do
    if [ "$remaining" -eq 0 ]; then
      echo "RCA: timed out waiting for $1" >&2
      exit 1
    fi
    remaining=$((remaining - 1))
    sleep 1
  done
}
