# The variables below are Nginx syntax and must stay literal.
# shellcheck disable=SC2016
set -eu
config=/etc/nginx/conf.d/default.conf
backend_host=${EASYSHELL_SERVER_HOST:-}
backend_host=${backend_host%:18080}
case $backend_host in
  ''|*[!A-Za-z0-9.-]*) echo 'RCA: configure the Server backend service address' >&2; exit 1 ;;
esac
search_domain=$(awk '$1 == "search" {print $2; exit}' /etc/resolv.conf)
case $search_domain in
  *.svc.*)
    case $backend_host in
      *.*) ;;
      *) backend_host=$backend_host.$search_domain ;;
    esac
    ;;
esac
resolver=$(awk '$1 == "nameserver" {print $2; exit}' /etc/resolv.conf)
case $resolver in
  ''|*[!0-9A-Fa-f.:]*) echo 'RCA: cannot find a DNS resolver' >&2; exit 1 ;;
  *:*) resolver="[$resolver]" ;;
esac
sed -i -e "s|^resolver .*|resolver $resolver valid=10s ipv6=off;|" \
  -e 's|\(set \$backend \)http://[^;]*;|\1'"http://$backend_host:18080;"'|' "$config"
grep -Fq 'set $backend http://'"$backend_host:18080;" "$config" || {
  echo 'RCA: review the Web proxy configuration for this image version' >&2
  exit 1
}
nginx -t
exec /docker-entrypoint.sh nginx -g 'daemon off;'
