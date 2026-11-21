#!/bin/sh
# Generates the deployment secrets on first boot and keeps them stable afterwards.
#
# Runs as a one-shot container before MySQL and the server start. Application secrets live in
# the "easyshell_secrets" volume; the MySQL root password and the business-account password
# live in a separate "db_root_secret" volume so the Server container never mounts the root
# password. Everything survives restarts and upgrades.
#
# An operator can still pin a value: whatever is passed through the environment on the
# first run is written to the volume instead of a random one.
set -eu
umask 077

SECRETS_DIR="${EASYSHELL_SECRETS_DIR:-/secrets}"
DB_SECRETS_DIR="${EASYSHELL_DB_SECRETS_DIR:-/db-root-secrets}"
REDIS_CONF_DIR="${EASYSHELL_REDIS_CONF_DIR:-/redis-conf}"

mkdir -p "$SECRETS_DIR" "$DB_SECRETS_DIR" "$REDIS_CONF_DIR"
chmod 700 "$SECRETS_DIR" "$DB_SECRETS_DIR"

# 32 alphanumeric characters: enough for HS256 keys and AES-256 key material, and safe to
# use inside URLs, JDBC properties and YAML without quoting problems.
generate() {
  tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 32
}

# Independent dispatch intent key: 32 random bytes, Base64 encoded for application use.
generate_dispatch_key() {
  head -c 32 /dev/urandom | base64 | tr -d '\n'
}

# seed_at <directory> <file> <env-var-with-optional-override>
seed_at() {
  dir="$1"
  file="$dir/$2"
  override_var="$3"
  eval "override=\${$override_var:-}"

  if [ ! -s "$file" ]; then
    if [ -n "$override" ]; then
      printf '%s' "$override" > "$file"
      echo "init-secrets: $2 taken from the environment"
    else
      if [ "$override_var" = "EASYSHELL_DISPATCH_HMAC_KEY" ]; then
        generate_dispatch_key > "$file"
      else
        generate > "$file"
      fi
      echo "init-secrets: $2 generated"
    fi
  else
    echo "init-secrets: $2 already present, keeping it"
  fi
  chmod 600 "$file"
}

seed() {
  seed_at "$SECRETS_DIR" "$1" "$2"
}

# Upgrade path: earlier releases kept the root password in the application secrets volume.
# Move it into the dedicated database volume before MySQL reads its new mount.
if [ -s "$SECRETS_DIR/db_password" ] && [ ! -s "$DB_SECRETS_DIR/db_password" ]; then
  cp "$SECRETS_DIR/db_password" "$DB_SECRETS_DIR/db_password"
  chmod 600 "$DB_SECRETS_DIR/db_password"
  echo "init-secrets: migrated db_password to the database secrets volume"
fi
# The server no longer mounts this file. Keeping it would reintroduce the root credential
# into the application secrets volume after the migration above.
rm -f "$SECRETS_DIR/db_password"

seed_at "$DB_SECRETS_DIR" db_password        MYSQL_PASSWORD
seed_at "$DB_SECRETS_DIR" db_app_password    MYSQL_APP_PASSWORD
seed jwt_secret             JWT_SECRET
seed encryption_key         ENCRYPTION_KEY
seed agent_register_secret  AGENT_REGISTER_SECRET
seed setup_token             EASYSHELL_SETUP_TOKEN
seed dispatch_hmac_key       EASYSHELL_DISPATCH_HMAC_KEY
seed redis_password          REDIS_PASSWORD

# Sandbox receives only this dedicated volume, never the application's secrets volume.
SANDBOX_SECRETS_DIR="${EASYSHELL_SANDBOX_SECRETS_DIR:-/sandbox-secrets}"
mkdir -p "$SANDBOX_SECRETS_DIR"
chmod 755 "$SANDBOX_SECRETS_DIR"
sandbox_key="$SANDBOX_SECRETS_DIR/code-sandbox-key"
if [ ! -s "$sandbox_key" ]; then
  generate > "$sandbox_key"
fi
# The non-root Sandbox image runs as 65532. The Server entrypoint copies it to a
# server-private file before dropping privileges, so 400 is enough here.
chown 65532:65532 "$sandbox_key"
chmod 400 "$sandbox_key"

# Redis reads this config and the password file from its own volume. The directory is
# mounted only into Redis (and this one-shot container).
redis_password="$(cat "$SECRETS_DIR/redis_password")"
{
  printf 'user default off\n'
  printf 'user easyshell on >%s ~* +@all\n' "$redis_password"
  printf 'appendonly yes\n'
} > "$REDIS_CONF_DIR/redis.conf"
printf '%s' "$redis_password" > "$REDIS_CONF_DIR/password"
chmod 644 "$REDIS_CONF_DIR/redis.conf" "$REDIS_CONF_DIR/password"
chmod 755 "$REDIS_CONF_DIR"

# server.env maps the files to the environment variables the server expects. The server
# entrypoint sources it and only fills variables that are not already set.
{
  printf 'MYSQL_PASSWORD=%s\n'          "$(cat "$DB_SECRETS_DIR/db_app_password")"
  printf 'REDIS_USERNAME=easyshell\n'
  printf 'REDIS_PASSWORD=%s\n'          "$redis_password"
  printf 'JWT_SECRET=%s\n'              "$(cat "$SECRETS_DIR/jwt_secret")"
  printf 'ENCRYPTION_KEY=%s\n'          "$(cat "$SECRETS_DIR/encryption_key")"
  printf 'AGENT_REGISTER_SECRET=%s\n'   "$(cat "$SECRETS_DIR/agent_register_secret")"
  printf 'EASYSHELL_SETUP_TOKEN=%s\n'    "$(cat "$SECRETS_DIR/setup_token")"
  printf 'EASYSHELL_DISPATCH_HMAC_KEY=%s\n' "$(cat "$SECRETS_DIR/dispatch_hmac_key")"
} > "$SECRETS_DIR/server.env"
chmod 600 "$SECRETS_DIR/server.env"

echo "init-secrets: ready"
