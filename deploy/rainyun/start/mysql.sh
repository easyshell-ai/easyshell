chmod 700 /db-root-secret /db-app-secret
root_file=/db-root-secret/password
app_file=/db-app-secret/password
if [ -d /var/lib/mysql/mysql ] && { [ ! -s "$root_file" ] || [ ! -s "$app_file" ]; }; then
  echo 'RCA: existing MySQL data requires the original credential files' >&2
  exit 1
fi
seed_secret "$root_file" 16
seed_secret "$app_file" 16
MYSQL_ROOT_PASSWORD=$(cat "$root_file")
MYSQL_PASSWORD=$(cat "$app_file")
export MYSQL_ROOT_PASSWORD MYSQL_PASSWORD
exec docker-entrypoint.sh mysqld --bind-address=0.0.0.0 --mysqlx=OFF \
  --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci \
  --log-bin-trust-function-creators=1
