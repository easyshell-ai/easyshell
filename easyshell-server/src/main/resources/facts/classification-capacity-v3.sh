# Print the capacity fields that are independently available.
cores=$(getconf _NPROCESSORS_ONLN)
ram=$(awk '$1 == "MemTotal:" && NF == 3 && $2 ~ /^[1-9][0-9]*$/ && $3 == "kB" {
    printf "%.0f\n", $2 * 1024
}' /proc/meminfo)
disk=$(
    if command -v timeout >/dev/null && command -v lsblk >/dev/null; then
        rows=$(timeout -k 1 4 lsblk -b -d -n -r -o TYPE,SIZE) || exit 1
        # Count only whole disks. Exclude partitions, loop devices and layered volumes.
        printf '%s\n' "$rows" | awk '
            $1 == "disk" {
                if (NF != 2 || $2 !~ /^[1-9][0-9]*$/) invalid = 1
                total += $2
            }
            END { if (!invalid && total > 0) printf "%.0f\n", total }
        '
    fi
)
capacity=
for field in "cpuCores=$cores" "ramBytes=$ram" "diskBytes=$disk"; do
    case "${field#*=}" in ''|0*|*[!0-9]*) ;; *) capacity="$capacity|$field" ;; esac
done
if [ -n "$capacity" ]; then
    printf 'CAPACITY|COMPLETE|OK%s\n' "$capacity"
else
    printf 'CAPACITY|UNSUPPORTED|CAPACITY_UNAVAILABLE\n'
fi
