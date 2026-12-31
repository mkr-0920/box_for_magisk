#!/bin/sh
# Host regression: replay xtables failures at the read-only command boundary.
set -eu
tmp=$(mktemp -d "${TMPDIR:-/tmp}/box-check.XXXXXXXX")
trap 'case "$tmp" in /*/box-check.????????) rm -rf -- "$tmp";; esac' EXIT
src=$(dirname "$0")/../box/scripts
sed -n '/^check_family()/,$p' "$src/box.network" | sed 's/\r$//;s|/proc/sys/net/ipv4/ip_forward|./forward|g;s|/proc/sys/net/ipv6/conf/all/forwarding|./forward6|g' > "$tmp/check"
sed -n '/^enable_network()/,/^}/p' "$src/box.iptables" | sed 's/\r$//' >> "$tmp/check"
cd "$tmp"
. ./check
network_mode=tun
tun_device=meta
ipv6=true
saved_pid=42
network_read() { :; }
box_policy_pid() { echo 42; }
box_policy_check_freezer() { return "${frozen:-0}"; }
probe_tun_device() { :; }
echo 1 > forward
echo 1 > forward6
sleep() { echo "$1" >> waits; }
probe() {
  [ "$2" = -C ] || { echo "Unexpected mutation: $*"; return 1; }
  [ "$1" = "$family" ] || return 0
  case "$mode" in
    temporary) [ ! -s waits ] || return 0 ;;
    missing) echo "Bad rule (does a matching rule exist in that chain?)." >&2; return 1 ;;
    other) echo "Permission denied" >&2; return 4 ;;
  esac
  echo "Can't lock /system/etc/xtables.lock: Try again" >&2
  echo "Another app is currently holding the xtables lock. Perhaps you want to use the -w option?" >&2
  return 4
}
iptables() { probe iptables "$@"; }
ip6tables() { probe ip6tables "$@"; }
exercise() {
  mode=$1
  : > waits
  rc=0
  network_check 2>error || rc=$?
  [ "$rc" = "$2" ] && [ "$(wc -l < waits)" -eq "$3" ] || { cat error; exit 1; }
}
for family in iptables ip6tables; do
  exercise temporary 0 1
  [ ! -s error ]
  exercise busy 75 3
  grep -q "^BOX_XTABLES_BUSY: $family " error
  ! grep -q Missing error
  exercise missing 1 0
  grep -q 'Missing tun IPv' error
  exercise other 1 0
  grep -q 'Permission denied' error
done
frozen=1 exercise busy 1 0

# Only a busy post-write probe can defer confirmation. Failed writes and
# failed rule matches must still reach the caller's cleanup path.
net_state=./state
net_boot=test
bin_name=clash
tun_table=2022
box_user=0 box_group=3005 redir_port=9797 tproxy_port=9898 quic=enable
IPV=iptables IP6V=ip6tables
read_config() { :; }
probe_user_group() { :; }
box_etc() { :; }
setup_network() { :; }
start_family() { return "${write_rc:-0}"; }
mode=busy
enable_network 2>error
[ "$forwarding_verified" = false ]
if write_rc=75 enable_network; then exit 1; fi
mode=missing
if enable_network 2>error; then exit 1; fi

# Read-only check must report disabled forwarding without mutating sysctls.
mode=temporary
echo 0 > forward
rc=0
network_check 2>error || rc=$?
[ "$rc" = 1 ] && grep -q 'IPv4 forwarding is disabled\.' error
[ "$(cat forward)" = 0 ]
network_forwarding_disabled

# Repair must refuse to touch sysctls when the live PID does not match.
saved_pid=99
if network_repair_forwarding 2>error; then exit 1; fi
[ "$(cat forward)" = 0 ]
saved_pid=42

# Repair restores IPv4 and IPv6 forwarding only while the live PID matches.
echo 0 > forward6
network_repair_forwarding 2>error
[ "$(cat forward)" = 1 ] && [ "$(cat forward6)" = 1 ]
grep -q 'Restored ./forward=1\.' error
grep -q 'Restored ./forward6=1\.' error
! network_forwarding_disabled
network_check 2>error
[ ! -s error ]

# Already-enabled forwarding is a silent no-op.
network_repair_forwarding 2>error
[ ! -s error ]

# Failed sysctl write (e.g., kernel/permission refusal) still reports failure.
rm -f forward
mkdir forward
if network_repair_forwarding 2>error; then exit 1; fi
grep -q 'Failed to restore IPv4 forwarding\.' error
if network_check 2>error; then exit 1; fi
grep -q 'IPv4 forwarding is disabled\.' error
rmdir forward
echo 1 > forward

echo "Network checks distinguish lock contention, rule loss, write errors and forwarding recovery."
