#!/system/bin/sh

box_dir="/data/adb/box"

run_as_root() {
    if [ "$(id -u)" = 0 ]; then
        "$@"
    else
        su -c "$*"
    fi
}

stop_service() {
    echo "Stopping Box service..."
    run_as_root "${box_dir}/scripts/box.tool" service stop
}

start_service() {
    echo "Starting Box service..."
    run_as_root "${box_dir}/scripts/box.tool" service start
}

print_summary() {
    local final_state net_line bin_name network_mode
    local dns_status transport extra extra_lower dns_check
    final_state=$(run_as_root "${box_dir}/scripts/box.tool" service-state 2>/dev/null)
    echo "--------------------------------"
    echo "Service: ${final_state:-unknown}"
    if [ "$final_state" = "running" ]; then
        net_line=$(run_as_root cat "${box_dir}/run/network.state" 2>/dev/null) || :
        if [ -n "$net_line" ]; then
            set -- $net_line
            bin_name=$3
            network_mode=$4
            if [ -n "$network_mode" ]; then
                echo "Mode: ${network_mode}${bin_name:+ (${bin_name})}"
            fi
        fi
    fi
    dns_status=$(run_as_root /system/bin/sh "${box_dir}/scripts/ctwap-dns.sh" --status 2>/dev/null) || :
    if [ -n "$dns_status" ]; then
        transport=$(printf '%s\n' "$dns_status" | sed -n 's/^transport=//p' | head -n 1)
        extra=$(printf '%s\n' "$dns_status" | sed -n 's/^extra=//p' | head -n 1)
        if [ -n "$transport" ]; then
            echo "Network: ${transport}${extra:+ (${extra})}"
        fi
        extra_lower=$(printf '%s' "$extra" | tr 'A-Z' 'a-z')
        if [ "$transport" = "mobile" ] && [ "$extra_lower" = "ctwap" ]; then
            dns_check=$(run_as_root /system/bin/sh "${box_dir}/scripts/ctwap-dns.sh" --check 2>/dev/null) || :
            [ -n "$dns_check" ] && echo "ctwap DNS: ${dns_check}"
        fi
    fi
    echo "--------------------------------"
}

rc=0
case "$(run_as_root "${box_dir}/scripts/box.tool" service-state)" in
    running) stop_service || rc=$? ;;
    stopped) start_service || rc=$? ;;
    *) echo "Could not read Box service state" >&2; exit 1 ;;
esac
print_summary
exit "$rc"
