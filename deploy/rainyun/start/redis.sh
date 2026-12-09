chmod 700 /redis-secret
seed_secret /redis-secret/password 16
digest=$(sha256sum /redis-secret/password)
cat > /tmp/easyshell-redis.conf <<EOF
bind 0.0.0.0
protected-mode yes
dir /data
appendonly yes
user default reset off
user easyshell on #${digest%% *} ~* &* +@all
EOF
chmod 644 /tmp/easyshell-redis.conf
exec docker-entrypoint.sh redis-server /tmp/easyshell-redis.conf
