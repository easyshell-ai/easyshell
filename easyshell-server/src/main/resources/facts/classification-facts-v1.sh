#!/bin/sh
# Only the v1 rows below go to the Agent's combined stdout/stderr stream.
exec 2>/dev/null
export PATH=/usr/bin:/bin LC_ALL=C

probe_os() {
    if [ -e /etc/os-release ] || [ -L /etc/os-release ]; then
        release=/etc/os-release
    elif [ -e /usr/lib/os-release ] || [ -L /usr/lib/os-release ]; then
        release=/usr/lib/os-release
    else
        printf 'OS|UNSUPPORTED|OS_RELEASE_UNAVAILABLE\n'
        return
    fi
    if [ ! -f "$release" ] || [ ! -r "$release" ]; then
        printf 'OS|FAILED|OS_RELEASE_INVALID\n'
        return
    fi
    arch=$(uname -m) || arch=
    case "$arch" in *[!a-z0-9._-]*) arch= ;; esac

    # Read at most 8193 bytes plus a separator and producer exit status.
    # Parse the three allowed assignments as data; never source this file.
    {
        head -c 8193 "$release"
        printf '\n!status=%s\n' "$?"
    } | awk -v arch="$arch" '
        function token(s, limit) {
            return length(s) <= limit && s ~ /^[a-z0-9._-]+$/
        }
        /^!status=/ {
            if (seenStatus++ || $0 != "!status=0") invalid = 1
            next
        }
        {
            bytes += length($0) + 1
            if (seenStatus || bytes > 8193) invalid = 1
        }
        /^(ID|ID_LIKE|VERSION_ID)=/ {
            pos = index($0, "=")
            key = substr($0, 1, pos - 1)
            value = substr($0, pos + 1)
            if (seen[key]++) invalid = 1
            quote = substr(value, 1, 1)
            if ((quote == "\"" || quote == "\047") && substr(value, length(value)) == quote)
                value = substr(value, 2, length(value) - 2)
            if (key == "ID" && token(value, 32)) id = value
            else if (key == "VERSION_ID" && token(value, 64)) version = value
            else if (key == "ID_LIKE" && length(value) <= 64 && value ~ /^[a-z0-9._-]+( [a-z0-9._-]+)*$/)
                like = value
            else if (value != "" || key == "ID")
                invalid = 1
        }
        END {
            if (invalid || seenStatus != 1) exit 1
            if (!token(arch, 32)) arch = ""
            state = id != "" ? "COMPLETE|OK" : "PARTIAL|OS_RELEASE_INCOMPLETE"
            printf "OS|%s", state
            if (id != "") printf "|distributionId=%s", id
            if (version != "") printf "|versionId=%s", version
            if (like != "") printf "|distributionLike=%s", like
            if (arch != "") printf "|arch=%s", arch
            printf "\n"
        }
    ' || printf 'OS|FAILED|OS_RELEASE_INVALID\n'
}

probe_packages() {
    case "$1" in
        *'|distributionId=ubuntu|'*|*'|distributionId=ubuntu'|\
        *'|distributionId=debian|'*|*'|distributionId=debian') ;;
        *'|distributionId='*) printf 'PACKAGES|UNSUPPORTED|DISTRIBUTION_UNSUPPORTED\n'; return ;;
        *) printf 'PACKAGES|PARTIAL|OS_UNAVAILABLE\n'; return ;;
    esac
    if ! command -v dpkg-query >/dev/null || ! command -v timeout >/dev/null \
        || [ ! -f /var/lib/dpkg/status ] || [ ! -r /var/lib/dpkg/status ] || [ ! -s /var/lib/dpkg/status ]; then
        printf 'PACKAGES|FAILED|DPKG_UNAVAILABLE\n'
        return
    fi

    # Scan the installed-package database so "no matching package" does not
    # have to be inferred from dpkg-query's nonzero glob-query exit code.
    {
        # dpkg-query, not the shell, expands these fields.
        # shellcheck disable=SC2016
        env -i PATH="$PATH" LC_ALL=C timeout -k 1 4 dpkg-query --admindir=/var/lib/dpkg -W \
            -f '${Package}\t${db:Status-Status}\t${db:Status-Eflag}\n' 2>&1
        printf '!status=%s\n' "$?"
    } | awk -F '\t' '
        function truth(value) { return value ? "true" : "false" }
        /^!status=/ {
            if (seenStatus++ || $0 != "!status=0") failed = 1
            next
        }
        {
            if (seenStatus || ++rows > 50000 || NF != 3 || $1 !~ /^[a-z0-9][a-z0-9+.-]+$/ ||
                $2 !~ /^(not-installed|config-files|half-installed|unpacked|half-configured|triggers-awaited|triggers-pending|installed)$/ ||
                $3 !~ /^(ok|reinstreq)$/) {
                incomplete = 1
                next
            }
            # Debian/Ubuntu mysql-server is a metapackage; server-core is
            # shared by other packages. Neither alone establishes installation.
            if ($1 ~ /^(mysql-server-[0-9]+(\.[0-9]+)*|mysql-community-server)$/) product = "server"
            else if ($1 ~ /^(mysql-client(-core)?-[0-9]+(\.[0-9]+)*|mysql-community-client(-core)?)$/) product = "client"
            else if ($1 ~ /^mariadb-server(-[0-9]+(\.[0-9]+)*)?$/) product = "mariadb"
            else next
            if ($3 != "ok") incomplete = 1
            else if ($2 == "installed") installed[product] = 1
            else if ($2 == "config-files" && product == "server") residual = 1
            else if ($2 != "config-files" && $2 != "not-installed") incomplete = 1
        }
        END {
            if (failed || seenStatus != 1 || rows == 0) exit 1
            if (incomplete) print "PACKAGES|PARTIAL|DPKG_QUERY_INCOMPLETE"
            else printf "PACKAGES|COMPLETE|OK|mysqlServerInstalled=%s|mysqlClientInstalled=%s|mariadbServerInstalled=%s|mysqlServerResidualConfig=%s\n",
                truth(installed["server"]), truth(installed["client"]), truth(installed["mariadb"]), truth(residual)
        }
    ' || printf 'PACKAGES|FAILED|DPKG_QUERY_FAILED\n'
}

probe_unit() {
    # Known unit names on the local system bus only. An alias is evidence
    # about that unit name, not about the identity of the running server.
    properties=$(env -i PATH="$PATH" LC_ALL=C timeout -k 1 3 systemctl --system --no-pager show \
        --property=LoadState --property=ActiveState "$1") || return 1
    load=''
    active=''
    while IFS= read -r property; do
        case "$property" in
            LoadState=?*) [ -z "$load" ] || return 1; load=${property#LoadState=} ;;
            ActiveState=?*) [ -z "$active" ] || return 1; active=${property#ActiveState=} ;;
            *) return 1 ;;
        esac
    done <<EOF
$properties
EOF
    case "$load:$active" in
        loaded:active) printf running ;;
        loaded:inactive|masked:inactive) printf inactive ;;
        loaded:failed|masked:failed) printf failed ;;
        not-found:inactive) printf absent ;;
        *) return 1 ;;
    esac
}

probe_services() {
    if ! command -v systemctl >/dev/null; then
        printf 'SERVICES|UNSUPPORTED|SYSTEMCTL_UNAVAILABLE\n'
    elif ! command -v timeout >/dev/null; then
        printf 'SERVICES|FAILED|TIMEOUT_TOOL_UNAVAILABLE\n'
    else
        mysql=$(probe_unit mysql.service)
        mariadb=$(probe_unit mariadb.service)
        if [ -n "$mysql" ] && [ -n "$mariadb" ]; then
            printf 'SERVICES|COMPLETE|OK|mysqlUnitState=%s|mariadbUnitState=%s\n' "$mysql" "$mariadb"
        elif [ -n "$mysql" ]; then
            printf 'SERVICES|PARTIAL|SYSTEMD_QUERY_INCOMPLETE|mysqlUnitState=%s\n' "$mysql"
        elif [ -n "$mariadb" ]; then
            printf 'SERVICES|PARTIAL|SYSTEMD_QUERY_INCOMPLETE|mariadbUnitState=%s\n' "$mariadb"
        else
            printf 'SERVICES|FAILED|SYSTEMD_QUERY_FAILED\n'
        fi
    fi
}

probe_containers() {
    if ! command -v docker >/dev/null; then
        printf 'CONTAINERS|UNSUPPORTED|DOCKER_UNAVAILABLE\n'
        return
    elif ! command -v timeout >/dev/null; then
        printf 'CONTAINERS|FAILED|TIMEOUT_TOOL_UNAVAILABLE\n'
        return
    fi
    format=$(printf '{{.Image}}\t{{.State}}')
    # Ignore inherited contexts, remote endpoints, credentials and TLS settings.
    # Fetch one extra row to detect incomplete coverage; never emit raw image
    # references, container names, inspect output, or unrecognized mappings.
    {
        env -i PATH="$PATH" LC_ALL=C timeout -k 1 4 docker --config /dev/null \
            --host unix:///var/run/docker.sock container ls --all --last 501 --format "$format"
        printf '!status=%s\n' "$?"
    } | awk -F '\t' '
        function truth(value) { return value ? "true" : "false" }
        /^!status=/ {
            if (seenStatus++ || $0 != "!status=0") failed = 1
            next
        }
        {
            if (seenStatus || ++rows > 500 || NF != 2 || $1 == "" || length($1) > 512 ||
                $2 !~ /^(created|running|paused|restarting|removing|exited|dead)$/) {
                incomplete = 1
                next
            }
            image = $1
            if (image ~ /@sha256:[a-f0-9]+$/ && length(image) - index(image, "@") == 71)
                sub(/@sha256:[a-f0-9]+$/, "", image)
            sub(/:[A-Za-z0-9_][A-Za-z0-9_.-]*$/, "", image)
            sub(/^(docker\.io|index\.docker\.io|registry-1\.docker\.io)\//, "", image)
            sub(/^library\//, "", image)
            if (image == "mysql" || image == "mariadb") {
                present[image] = 1
                if ($2 == "running") running[image] = 1
                if ($2 == "created") created[image] = 1
            }
        }
        END {
            if (failed || seenStatus != 1) exit 1
            if (incomplete) print "CONTAINERS|PARTIAL|DOCKER_QUERY_INCOMPLETE"
            else printf "CONTAINERS|COMPLETE|OK|mysqlPresent=%s|mysqlCreated=%s|mysqlRunning=%s|mariadbPresent=%s|mariadbCreated=%s|mariadbRunning=%s\n",
                truth(present["mysql"]), truth(created["mysql"]), truth(running["mysql"]),
                truth(present["mariadb"]), truth(created["mariadb"]), truth(running["mariadb"])
        }
    ' || printf 'CONTAINERS|FAILED|DOCKER_QUERY_FAILED\n'
}

printf 'EASYSHELL_HOST_FACTS|1\n'
os=$(probe_os)
printf '%s\n' "$os"
probe_packages "$os"
probe_services
probe_containers
printf 'EASYSHELL_HOST_FACTS_END|1\n'
