#!/bin/bash
set -eu
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
mkdir -p "$dir/fixture/scripts" "$dir/fixture/run" "$dir/fixture/bin"
cd "$dir/fixture"
cp "$OLDPWD/box/scripts/ctwap-dns.sh" scripts/
cat > scripts/box.policy <<'EOF'
box_policy_awk() { awk "$@"; }
box_policy_pid() { echo 123; }
EOF
cat > scripts/box.network <<'EOF'
box_run="$PWD/run"
net_boot=12345678-1234-1234-1234-123456789012
network_read(){ bin_name=clash; network_mode=tun; saved_pid=123; }
network_forwarding_disabled(){ [ -f "$PWD/forwarding_disabled" ]; }
network_check(){ [ ! -f "$PWD/forwarding_disabled" ] || { echo 'IPv4 forwarding is disabled.' >&2; return 1; }; return "${CHECK_RC:-0}"; }
EOF
cat > scripts/box.iptables <<'EOF'
#!/bin/sh
if [ "$1" = repair-forwarding ]; then
  printf 'repaired\n' >> "$PWD/repairs"
  [ "${REPAIR_FAIL:-0}" = 0 ] || exit 1
  rm -f "$PWD/forwarding_disabled"
  exit 0
fi
exit 1
EOF
chmod +x scripts/box.iptables
cat > bin/id <<'EOF'
#!/bin/sh
echo 0
EOF
cat > bin/dumpsys <<'EOF'
#!/bin/sh
if [ "$1" = connectivity ]; then
  case "${NET_MOCK:-ctwap}" in
    none)
      printf 'Active default network: none\n'
      ;;
    wifi)
      printf 'Active default network: 106\nNetworkAgentInfo{network{106} ni{WIFI[] CONNECTED extra: "Home-WiFi_5G"} InterfaceName: wlan0 DnsAddresses: [ 192.168.1.1 ]\n'
      ;;
    ctnet)
      printf 'Active default network: 107\nNetworkAgentInfo{network{107} ni{MOBILE[LTE] CONNECTED extra: ctnet} InterfaceName: rmnet_data1 DnsAddresses: [ 202.102.192.68 ]\n'
      ;;
    unknown)
      printf 'Active default network: 108\nNetworkAgentInfo{network{108} ni{ETHERNET[] CONNECTED} InterfaceName: eth0 DnsAddresses: [ 8.8.8.8 ]\n'
      ;;
    *)
      printf 'Active default network: 105\nNetworkAgentInfo{network{105} ni{MOBILE[NR] CONNECTED extra: ctwap} InterfaceName: rmnet_data3 DnsAddresses: [ %s ]\n' "${CARRIER:-}"
      ;;
  esac
else
  printf 'NetId: 105\n'
  if [ -s resolver ]; then
    printf '  DNS servers: # IP\n'
    for ip in $(cat resolver); do printf '    %s (64, 64, 0, 0, 0, 2ms, 1s)\n' "$ip"; done
  else
    printf '  No DNS servers defined\n'
  fi
  printf '  Interface names: []\n  Private DNS mode: %s\n\n' "${PRIVATE_DNS:-OFF}"
fi
EOF
cat > bin/app_process <<'EOF'
#!/bin/sh
shift 4
printf '%s\n' "$*" > resolver
printf 'applied\n' >> writes
printf 'Applied ctwap DNS: %s\n' "$*" >&2
EOF
chmod +x bin/*
export PATH="$PWD/bin:$PATH"
fixture(){ bash scripts/ctwap-dns.sh "$@" 2>/dev/null; }
key=12345678-1234-1234-1234-123456789012:105:rmnet_data3
printf '%s\n' '223.5.5.5 119.29.29.29' > resolver
fixture --status | grep -qx 'current=223.5.5.5 119.29.29.29'
fixture --status | grep -qx 'state=unmarked'
fixture --apply-saved "$key" | grep -qx 'reason=changed'
test ! -e writes
: > resolver
PRIVATE_DNS=STRICT fixture --apply-saved "$key" | grep -qx 'reason=private_dns'
test ! -e writes
fixture
test "$(cat resolver)" = '223.5.5.5 119.29.29.29'
fixture --status | grep -qx 'state=managed'
echo 1.1.1.1 > ctwap-dns.conf
fixture --apply-saved wrong-network | grep -qx 'reason=changed'
CARRIER=223.5.5.5 fixture --apply-saved "$key" | grep -qx 'reason=existing'
test "$(wc -l < writes)" -eq 1
fixture --apply-saved "$key" | grep -qx 'reason=applied'
fixture --status | grep -qx 'current=1.1.1.1'
test "$(wc -l < writes)" -eq 2
fixture --apply-saved "$key" | grep -qx 'reason=applied'
test "$(wc -l < writes)" -eq 3
echo 8.8.8.8 > resolver
fixture --watch
fixture --apply-saved "$key" 9.9.9.9 | grep -qx 'reason=changed'
CARRIER=8.8.8.8 fixture --apply-saved "$key" 8.8.8.8 | grep -qx 'reason=existing'
test "$(wc -l < writes)" -eq 3
fixture --apply-saved "$key" 8.8.8.8 | grep -qx 'reason=applied'
: > resolver
PRIVATE_DNS=STRICT fixture --watch
CHECK_RC=1 fixture --watch
test "$(wc -l < writes)" -eq 4
fixture --watch
fixture --watch
test "$(cat resolver)" = '1.1.1.1'
test "$(wc -l < writes)" -eq 5

# Disabled forwarding blocks read-only status without mutating, but watch/apply
# repairs forwarding before checking eligibility and applying DNS.
: > resolver
: > forwarding_disabled
fixture --status | grep -qx 'reason=tun_not_ready'
test ! -e repairs
test -f forwarding_disabled
REPAIR_FAIL=1 fixture --watch
test "$(wc -l < repairs)" -eq 1
test "$(wc -l < writes)" -eq 5
test ! -s resolver
fixture --watch
test "$(wc -l < repairs)" -eq 2
test ! -f forwarding_disabled
test "$(cat resolver)" = '1.1.1.1'
test "$(wc -l < writes)" -eq 6

# Verify transport and extra fields in --status output and line order.
status_out=$(fixture --status)
printf '%s\n' "$status_out" | grep -qx 'transport=mobile'
printf '%s\n' "$status_out" | grep -qx 'extra=ctwap'
test "$(printf '%s\n' "$status_out" | sed 's/=.*//' | paste -sd, -)" = 'state,reason,network,current,preferred,transport,extra'

NET_MOCK=wifi fixture --status | grep -qx 'transport=wifi'
NET_MOCK=wifi fixture --status | grep -qx 'extra=Home-WiFi_5G'
NET_MOCK=ctnet fixture --status | grep -qx 'transport=mobile'
NET_MOCK=ctnet fixture --status | grep -qx 'extra=ctnet'
NET_MOCK=none fixture --status | grep -qx 'transport=none'
NET_MOCK=none fixture --status | grep -qx 'extra='
NET_MOCK=unknown fixture --status | grep -qx 'transport=unknown'
NET_MOCK=unknown fixture --status | grep -qx 'extra='

# Verify timestamped human-readable logs (--check and CtwapDns stderr), while
# keeping --status strictly key=value without timestamps.
fixture --check | grep -Eq '^\[[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\] Skip: network 105 already uses Box DNS: 1\.1\.1\.1$'
NET_MOCK=wifi fixture --check | grep -Eq '^\[[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\] Skip: default network is not ctwap$'
: > resolver
apply_err=$(bash scripts/ctwap-dns.sh 2>&1)
printf '%s\n' "$apply_err" | grep -Eq '^\[[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\] Applied ctwap DNS: 1\.1\.1\.1$'
echo 'ctwap DNS checks passed'
