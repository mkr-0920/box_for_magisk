#!/system/bin/sh
# Read or supplement Android DNS on the default ctwap network.
[ "$(id -u)" = 0 ] || { echo 'Run as root'; exit 1; }
scripts_dir="${0%/*}"
. "$scripts_dir/box.policy" || exit 1
. "$scripts_dir/box.network" || exit 1

settings="$box_run/../ctwap-dns.conf"
applied="$box_run/ctwap-dns.applied"
read_settings() {
  if [ -s "$settings" ]; then
    read -r primary secondary < "$settings" || exit 1
  else
    primary=223.5.5.5 secondary=119.29.29.29
  fi
  preferred="$primary${secondary:+ $secondary}"
}

inspect_resolver() {
  state=no_network
  current=
  network_key=
  transport=none
  extra=
  snapshot=$(dumpsys connectivity | grep -e 'Active default network:' -e 'NetworkAgentInfo{network{')
  netid=$(printf '%s\n' "$snapshot" | sed -n 's/.*Active default network: //p' | head -n 1)
  case "$netid" in ''|*[!0-9]*) return ;; esac
  network=$(printf '%s\n' "$snapshot" | box_policy_awk -v key="network{$netid}" '
    /NetworkAgentInfo/ && index($0, key) {print; exit}')
  if [ -z "$network" ]; then
    transport=none
  elif printf '%s\n' "$network" | grep -qi 'ni{WIFI'; then
    transport=wifi
    extra=$(printf '%s\n' "$network" | sed -n 's/.*ni{[Ww][Ii][Ff][Ii][^}]*extra:[[:space:]]*\([^}]*\)}.*/\1/p' | sed 's/[[:space:]]*$//')
    case "$extra" in
      '"'*'"') extra=${extra#\"}; extra=${extra%\"} ;;
    esac
    case "$extra" in
      ""|"<unknown ssid>"|"(none)"|"none") extra= ;;
      *) extra=$(printf '%s' "$extra" | tr -cd 'a-zA-Z0-9_.-') ;;
    esac
  elif printf '%s\n' "$network" | grep -qi 'ni{MOBILE'; then
    transport=mobile
    extra=$(printf '%s\n' "$network" | sed -n 's/.*ni{[Mm][Oo][Bb][Ii][Ll][Ee][^}]*extra:[[:space:]]*\([^}]*\)}.*/\1/p' | sed 's/[[:space:]]*$//' | tr -cd 'a-zA-Z0-9_.-')
  else
    transport=unknown
  fi
  state=not_ctwap
  printf '%s\n' "$network" | grep -qi 'ni{MOBILE.*extra: ctwap}' || return
  state=unavailable
  iface=$(printf '%s\n' "$network" | sed -n 's/.*InterfaceName: \([a-zA-Z0-9_.-]*\).*/\1/p')
  [ -n "$iface" ] || return
  network_key="$net_boot:$netid:$iface"
  block=$(dumpsys dnsresolver | sed -n "/NetId: $netid$/,/^$/p")
  # Only read the address column in the DNS servers section, never statistics
  # or DoT and DoH entries. Both IPv4 and IPv6 may be present in Android.
  current=$(printf '%s\n' "$block" | box_policy_awk '
    /^[ \t]*DNS servers:/ {servers=1; next}
    servers && $1 ~ /^[0-9a-fA-F:.]+(%[a-zA-Z0-9_.-]+)?$/ && $1 ~ /[.:]/ {
      printf "%s%s", (count++ ? " " : ""), $1
      next
    }
    servers {exit}')
  if [ -n "$current" ]; then
    state=existing
    # Own an entry only when the current addresses still match this network
    # and Android LinkProperties still have no carrier-supplied DNS.
    if printf '%s\n' "$network" | grep -Eq 'DnsAddresses: \[[[:space:]]*\]'; then
      state=unmarked
      if [ "$(cat "$applied" 2>/dev/null)" = "$network_key $current" ]; then
        state=managed
      fi
    fi
  elif printf '%s\n' "$block" | grep -q 'No DNS servers defined' &&
       printf '%s\n' "$network" | grep -Eq 'DnsAddresses: \[[[:space:]]*\]'; then
    state=missing
  fi
}

eligibility() {
  case "$state" in managed|missing|unmarked) ;; *) reason="$state"; return 1 ;; esac
  if ! printf '%s\n' "$block" | grep -q 'Private DNS mode: OFF'; then
    reason=private_dns
    return 1
  fi
  if ! network_read || [ "$bin_name" != clash ] || [ "$network_mode" != tun ]; then
    reason=tun_not_ready
    return 1
  fi
  if network_check >&2; then
    reason=ready
    return 0
  elif [ "$?" = 75 ]; then
    reason=busy
  else
    reason=tun_not_ready
  fi
  return 1
}

report_status() {
  printf 'state=%s\nreason=%s\nnetwork=%s\ncurrent=%s\npreferred=%s\ntransport=%s\nextra=%s\n' \
    "$state" "$reason" "$network_key" "$current" "$preferred" "$transport" "$extra"
}

log_ts() {
  printf '[%s] %s\n' "$(date '+%m-%d %H:%M:%S')" "$1"
}

describe() {
  local msg
  case "$reason" in
    ready) msg="Eligible: ctwap network $netid; current DNS: ${current:-none}" ;;
    existing|unmarked) msg="Skip: network $netid already has DNS: $current" ;;
    managed) msg="Skip: network $netid already uses Box DNS: $current" ;;
    changed) msg='Skip: default network or resolver changed' ;;
    unavailable) msg='Skip: resolver status unavailable' ;;
    private_dns) msg='Skip: private DNS is enabled or its status is unavailable' ;;
    not_ctwap) msg='Skip: default network is not ctwap' ;;
    no_network) msg='Skip: no default network' ;;
    busy) msg='Skip: xtables busy, cannot confirm TUN forwarding' ;;
    tun_not_ready) msg='Skip: Clash TUN is not ready' ;;
    apply_failed) msg='ctwap DNS apply failed' ;;
    *) return 0 ;;
  esac
  log_ts "$msg"
}

case "$1" in
  --status|--check)
    read_settings
    inspect_resolver
    reason="$state"
    eligibility || :
    if [ "$1" = --status ]; then report_status; else
      case "$state" in managed|unmarked) reason="$state" ;; esac
      describe
    fi
    exit 0 ;;
  --apply-saved) manual=true ;;
  --watch) manual=false; exec 1>/dev/null ;;
  "") manual=false ;;
  *) exit 1 ;;
esac

lock="$box_run/ctwap-dns.lock.$net_boot"
if ! mkdir "$lock" 2>/dev/null; then
  if [ "$manual" = true ]; then
    read_settings
    inspect_resolver
    reason=busy
    report_status
  fi
  exit 0
fi
trap 'rmdir "$lock"' EXIT
trap 'exit 1' HUP INT TERM
read_settings
# Re-read under the lock and compare both the network and its DNS just before
# writing. Automatic repair still only fills in missing DNS.
inspect_resolver
reason="$state"
if [ "$manual" = true ] && [ "$network_key" != "$2" ]; then
  reason=changed
elif [ "$state" = unmarked ] && [ "$manual" = true ] && [ "$3" != "$current" ]; then
  reason=changed
elif [ "$state" = missing ] || { [ "$manual" = true ] && { [ "$state" = managed ] || [ "$state" = unmarked ]; }; }; then
  original="$network_key:$state:$current"
  if network_read && [ "$bin_name" = clash ] && [ "$network_mode" = tun ] &&
     network_forwarding_disabled; then
    "$scripts_dir/box.iptables" repair-forwarding >&2 || :
  fi
  if ! eligibility && [ "$reason" = busy ]; then
    sleep 2
    eligibility || :
  fi
  if [ "$reason" = ready ]; then
    original_pid=$saved_pid
    inspect_resolver
    if [ "$original" != "$network_key:$state:$current" ] ||
       [ "$(box_policy_pid)" != "$original_pid" ] ||
       ! printf '%s\n' "$block" | grep -q 'Private DNS mode: OFF'; then
      reason=changed
    else
      set -- "$netid" apply "$primary"
      if [ -n "$secondary" ]; then set -- "$@" "$secondary"; fi
      if apply_out=$(CLASSPATH=/data/adb/box/tools/ctwap-dns.dex:/apex/com.android.tethering/javalib/service-connectivity.jar:/system/framework/services.jar \
        app_process /system/bin CtwapDns "$@" 2>&1); then
        if [ -n "$apply_out" ]; then
          ts=$(date '+%m-%d %H:%M:%S')
          printf '%s\n' "$apply_out" | while IFS= read -r line; do
            printf '[%s] %s\n' "$ts" "$line" >&2
          done
        fi
        (umask 077; printf '%s %s\n' "$network_key" "$preferred" > "$applied") || exit 1
        target="$network_key"
        inspect_resolver
        [ "$network_key" = "$target" ] && [ "$state" = managed ] && [ "$current" = "$preferred" ] && reason=applied || reason=unconfirmed
      else
        if [ -n "$apply_out" ]; then
          ts=$(date '+%m-%d %H:%M:%S')
          printf '%s\n' "$apply_out" | while IFS= read -r line; do
            printf '[%s] %s\n' "$ts" "$line" >&2
          done
        fi
        reason=apply_failed
      fi
    fi
  fi
fi
if [ "$manual" = true ]; then
  report_status
else
  case "$reason" in
    applied) ;;
    unconfirmed) log_ts 'Could not verify applied ctwap DNS'; exit 1 ;;
    apply_failed) describe; exit 1 ;;
    *) describe ;;
  esac
fi
