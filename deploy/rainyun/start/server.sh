chmod 700 /secrets
setup_token=${EASYSHELL_SETUP_TOKEN:-}
case $setup_token in
  *[!A-Za-z0-9_-]*) echo 'RCA: setup token must contain only letters, digits, _ or -' >&2; exit 1 ;;
esac
if [ "${#setup_token}" -lt 32 ] || [ "${#setup_token}" -gt 96 ]; then
  echo 'RCA: setup token must be 32–96 characters' >&2
  exit 1
fi
if [ -s /secrets/setup_token ]; then
  if [ "$(cat /secrets/setup_token)" != "$setup_token" ]; then
    echo 'RCA: keep the original setup token option when restarting or upgrading' >&2
    exit 1
  fi
else
  tmp=$(mktemp /secrets/setup_token.XXXXXX)
  printf '%s' "$setup_token" > "$tmp"
  mv -f "$tmp" /secrets/setup_token
fi

wait_for_file /db-app-secret/password
wait_for_file /redis-secret/password
if [ ! -s /secrets/dispatch_hmac_key ]; then
  tmp=$(mktemp /secrets/dispatch_hmac_key.XXXXXX)
  head -c 32 /dev/urandom | base64 | tr -d '\n' > "$tmp"
  if [ "$(wc -c < "$tmp")" -ne 44 ]; then
    rm -f "$tmp"
    echo 'RCA: could not generate dispatch key' >&2
    exit 1
  fi
  mv -f "$tmp" /secrets/dispatch_hmac_key
fi
seed_secret /secrets/jwt_secret 32
seed_secret /secrets/encryption_key 16
seed_secret /secrets/agent_register_secret 16

MYSQL_PASSWORD=$(cat /db-app-secret/password)
REDIS_PASSWORD=$(cat /redis-secret/password)
JWT_SECRET=$(cat /secrets/jwt_secret)
ENCRYPTION_KEY=$(cat /secrets/encryption_key)
AGENT_REGISTER_SECRET=$(cat /secrets/agent_register_secret)
EASYSHELL_DISPATCH_HMAC_KEY=$(cat /secrets/dispatch_hmac_key)
export MYSQL_PASSWORD REDIS_PASSWORD JWT_SECRET ENCRYPTION_KEY AGENT_REGISTER_SECRET EASYSHELL_DISPATCH_HMAC_KEY

# The RCA importer can use the mount path as its name; keep these paths short.
# The image entrypoint only fixes ownership at its original volume paths.
chown -R 10001:10001 /es/attachments /es/reports /es/runtime
chmod 700 /es/runtime

# RCA variables can supply a host alone or a host with the service port.
MYSQL_HOST=${MYSQL_HOST%:3306}
REDIS_HOST=${REDIS_HOST%:6379}
case $MYSQL_HOST in
  ''|*[!A-Za-z0-9.-]*) echo 'RCA: configure the MySQL internal service address' >&2; exit 1 ;;
esac
case $REDIS_HOST in
  ''|*[!A-Za-z0-9.-]*) echo 'RCA: configure the Redis internal service address' >&2; exit 1 ;;
esac
export MYSQL_HOST REDIS_HOST

# MySQL's initialization server is socket-only; wait for the real TCP server.
timeout 300 bash -c 'until ( : >"/dev/tcp/$MYSQL_HOST/$MYSQL_PORT" && : >"/dev/tcp/$REDIS_HOST/$REDIS_PORT" ) 2>/dev/null; do sleep 1; done'
exec /opt/easyshell/scripts/server-entrypoint.sh
