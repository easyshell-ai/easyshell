#!/bin/sh
# Local inventory, using only existing tools and their visible metadata.
export LC_ALL=C PATH=/usr/sbin:/usr/bin:/sbin:/bin
unset SYSTEMD_HOST SYSTEMD_MACHINE SYSTEMD_BUS_ADDRESS DBUS_SYSTEM_BUS_ADDRESS
unset DOCKER_HOST DOCKER_CONTEXT DOCKER_TLS_VERIFY DOCKER_CERT_PATH DOCKER_API_VERSION
unset CONTAINER_HOST CONTAINER_CONNECTION
exec 2>/dev/null

empty_section() {
    printf 'SECTION|%s\nEND|%s|%s|0\n' "$1" "$1" "$2"
}

collect() {
    source=$1
    shift
    # Bound command time, input bytes, rows and output bytes independently.
    # The final input marker distinguishes a full successful read from a cut stream.
    {
        timeout -k 1 3 "$@"
        printf '\n__EASYSHELL_INVENTORY_INPUT_STATUS__|%s\n' "$?"
    } | head -c 1048576 | awk -v source="$source" '
        function emit(name, version, detail,    row) {
            if (name == "" || length(name) > 160 || length(version) > 192 || length(detail) > 160 ||
                (name version detail) ~ /[[:cntrl:]|]/) {
                incomplete = 1
                return
            }
            row = "ITEM|" name "|" version "|" detail
            if (row in seen) return
            if (count >= 1200 || bytes + length(row) + 1 > 72000) {
                incomplete = 1
                return
            }
            seen[row] = 1
            rows[++count] = row
            bytes += length(row) + 1
        }
        function apk_record(    key) {
            if (!apk_lines) return
            if (!apk_duplicate && apk["P"] != "" && apk["V"] != "" && apk["A"] != "")
                emit(apk["P"], apk["V"], apk["A"])
            else incomplete = 1
            for (key in apk) delete apk[key]
            apk_lines = apk_duplicate = 0
        }
        BEGIN { FS = "\t" }
        /^__EASYSHELL_INVENTORY_INPUT_STATUS__\|[0-9]+$/ {
            if (status_set) invalid_status = 1
            status_set = 1
            sub(/^.*\|/, "")
            exit_code = $0 + 0
            next
        }
        status_set { invalid_status = 1; next }
        source == "OS" {
            if ($0 !~ /^(ID|VERSION_ID)=/) next
            key = $0
            sub(/=.*/, "", key)
            sub(/^[^=]*=/, "")
            quote = substr($0, 1, 1)
            if ((quote == "\"" || quote == sprintf("%c", 39)) && substr($0, length($0), 1) == quote)
                $0 = substr($0, 2, length($0) - 2)
            if ($0 !~ /^[a-zA-Z0-9._-]+$/ || key in os) incomplete = 1
            else os[key] = $0
            next
        }
        source == "APK" {
            if ($0 == "") { apk_record(); next }
            apk_lines++
            if ($0 ~ /^[PVA]:/) {
                key = substr($0, 1, 1)
                if (key in apk) apk_duplicate = 1
                apk[key] = substr($0, 3)
            } else if ($0 !~ /^[A-Za-z]:/) apk_duplicate = 1
            next
        }
        /^ *$/ { next }
        source == "DPKG" {
            if (NF != 4 || $4 !~ /^[a-z]+ [a-z]+ [a-z-]+$/) incomplete = 1
            else if ($4 ~ / ok installed$/) emit($1, $2, $3)
            else if ($4 ~ / installed$/) incomplete = 1
            next
        }
        source == "RPM" || source == "DOCKER" || source == "PODMAN" {
            if (NF != 3 || $2 == "" || $3 == "") incomplete = 1
            else emit($1, $2, $3)
            next
        }
        source == "PACMAN" || source == "SYSTEMD" {
            sub(/^[[:blank:]]+/, "")
            fields = split($0, values, /[[:blank:]]+/)
            if (source == "PACMAN" && fields == 2) emit(values[1], values[2], "")
            else if (source == "SYSTEMD" && fields >= 4 && values[1] ~ /\.[a-z]+$/)
                emit(values[1], "", values[2] " " values[3] " " values[4])
            else incomplete = 1
            next
        }
        source == "PROCESS" {
            # comm is the kernel command name; never ask ps for args or cmdline.
            sub(/^ +/, "")
            if (NR == 1 && $0 ~ /^PID[[:blank:]]+(COMMAND|COMM)$/) next
            if ($0 !~ /^[0-9]+[[:blank:]]+[^[:blank:]]/) { incomplete = 1; next }
            pid = $0
            sub(/[[:blank:]].*$/, "", pid)
            sub(/^[0-9]+[[:blank:]]+/, "")
            emit($0, "", pid)
        }
        END {
            if (source == "OS" && "ID" in os) emit(os["ID"], os["VERSION_ID"], "")
            if (invalid_status || (!count && (!status_set || exit_code || incomplete || source == "OS"))) {
                state = "FAILED"
                count = 0
            } else if (!status_set || exit_code || incomplete) state = "LIMITED"
            else state = "COMPLETE"
            print "SECTION|" source
            for (i = 1; i <= count; i++) print rows[i]
            print "END|" source "|" state "|" (count + 0)
        }
    '
}

tool_section() {
    source=$1
    tool=$2
    shift 2
    if command -v "$tool" >/dev/null; then
        collect "$source" "$tool" "$@"
    else
        empty_section "$source" UNSUPPORTED
    fi
}

printf 'EASYSHELL_HOST_INVENTORY|1\n'
if ! command -v awk >/dev/null || ! command -v head >/dev/null || ! command -v timeout >/dev/null; then
    for source in OS DPKG RPM APK PACMAN SYSTEMD PROCESS DOCKER PODMAN; do
        empty_section "$source" FAILED
    done
else
    if [ -r /etc/os-release ]; then
        collect OS cat /etc/os-release
    elif [ -r /usr/lib/os-release ]; then
        collect OS cat /usr/lib/os-release
    elif [ -e /etc/os-release ] || [ -e /usr/lib/os-release ]; then
        empty_section OS FAILED
    else
        empty_section OS UNSUPPORTED
    fi
    # dpkg-query expands its format fields.
    # shellcheck disable=SC2016
    tool_section DPKG dpkg-query -W '-f=${Package}\t${Version}\t${Architecture}\t${Status}\n'
    tool_section RPM rpm -qa --qf '%{NAME}\t%{EPOCHNUM}:%{VERSION}-%{RELEASE}\t%{ARCH}\n'
    if [ -r /lib/apk/db/installed ]; then
        collect APK cat /lib/apk/db/installed
    elif [ -e /lib/apk/db/installed ] || command -v apk >/dev/null; then
        empty_section APK FAILED
    else
        empty_section APK UNSUPPORTED
    fi
    tool_section PACMAN pacman -Q
    tool_section SYSTEMD systemctl --system --plain --full --no-legend --no-pager --all list-units
    if command -v ps >/dev/null; then
        # The child Shell detects BusyBox without querying process data twice.
        # shellcheck disable=SC2016
        collect PROCESS /bin/sh -c '
            case "$(ps --help 2>&1)" in
                *BusyBox*) exec ps -o pid,comm ;;
                *) exec ps -e -o pid= -o comm= ;;
            esac
        '
    else
        empty_section PROCESS UNSUPPORTED
    fi
    container_format=$(printf '{{.Names}}\t{{.Image}}\t{{.State}}')
    docker_socket=/var/run/docker.sock
    if [ ! -S "$docker_socket" ]; then
        docker_socket="/run/user/$(id -u)/docker.sock"
    fi
    if [ -S "$docker_socket" ]; then
        tool_section DOCKER docker --host "unix://$docker_socket" ps --all --format "$container_format"
    else
        empty_section DOCKER UNSUPPORTED
    fi
    tool_section PODMAN podman --remote=false ps --all --format "$container_format"
fi
printf 'EASYSHELL_HOST_INVENTORY_END|1\n'
