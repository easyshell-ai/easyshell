#!/bin/sh
# Idempotent upgrade helper: existing MySQL data directories were initialised before the
# business account existed, so the official image will not create it again. This one-shot
# service runs after MySQL is healthy and before the Server starts.
set -eu
umask 077

DB_SECRETS_DIR="${EASYSHELL_DB_SECRETS_DIR:-/db-root-secrets}"
MYSQL_HOST="${MYSQL_HOST:-easyshell-mysql}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_DATABASE="${MYSQL_DATABASE:-easyshell}"

case "$MYSQL_DATABASE" in
  *[!A-Za-z0-9_]*) echo "upgrade-db-app-user: invalid database name" >&2; exit 1 ;;
esac
case "$MYSQL_PORT" in
  ''|*[!0-9]*) echo "upgrade-db-app-user: invalid database port" >&2; exit 1 ;;
esac

root_password="$(cat "$DB_SECRETS_DIR/db_password")"
app_password="$(cat "$DB_SECRETS_DIR/db_app_password")"
case "$app_password" in
  *"'"*|*\\*) echo "upgrade-db-app-user: MYSQL_APP_PASSWORD contains an unsupported character" >&2; exit 1 ;;
esac

# MYSQL_PWD keeps the root credential out of argv (visible in ps). Never echo it.
MYSQL_PWD="$root_password" mysql --protocol=tcp -h "$MYSQL_HOST" -P "$MYSQL_PORT" -u root --batch --skip-column-names <<SQL
CREATE USER IF NOT EXISTS 'easyshell'@'%' IDENTIFIED BY '${app_password}';
ALTER USER 'easyshell'@'%' IDENTIFIED BY '${app_password}';
GRANT ALL PRIVILEGES ON \`${MYSQL_DATABASE}\`.* TO 'easyshell'@'%';
FLUSH PRIVILEGES;
SQL

echo "upgrade-db-app-user: business account ready"
