#!/bin/sh
# Exercise cgroup parsing and failed migration without touching host cgroups.
set -eu
tmp=$(mktemp -d "${TMPDIR:-/tmp}/box-freezer.XXXXXXXX")
trap 'case "$tmp" in /*/box-freezer.????????) rm -rf -- "$tmp";; esac' EXIT
sed 's|/sys/fs/cgroup|./cg|g;s|/proc/|./proc/|g;s/\r$//' \
  "$(dirname "$0")/../box/scripts/box.policy" > "$tmp/policy"
cd "$tmp"
. ./policy
app=/apps/uid_10472/pid_7575
mkdir -p "proc/$$" "cg$app"
group="proc/$$/cgroup"
echo 'unmodified' > cg/cgroup.procs

# Older v1 devices and non-application launchers need no migration.
echo '4:memory:/apps/com.sukisu.nova' > "$group"
box_policy_detach_launcher
touch cg/cgroup.controllers
for path in / /system /apps/uid_10472 /apps/uid_1/pid_invalid; do
  echo "0::$path" > "$group"
  box_policy_detach_launcher
  box_policy_check_freezer "$$"
done

expect_error() {
  local kind=$1
  shift
  if "$@" 2>error; then echo "Expected $kind from $1" >&2; exit 1; fi
  grep -q "^BOX_FREEZER: $kind " error
}

expect_error unreadable box_policy_check_freezer 0
echo '0::/uid_10472/pid_7575' > "$group"
expect_error inherited box_policy_check_freezer "$$"
printf '5:freezer:/\n4:memory:/apps/com.sukisu.nova\n0::%s\n' "$app" > "$group"
echo 'frozen 0' > "cg$app/cgroup.events"
expect_error inherited box_policy_check_freezer "$$"
echo 'frozen 1' > "cg$app/cgroup.events"
expect_error frozen box_policy_check_freezer "$$"
rm cg/cgroup.controllers
expect_error inherited box_policy_detach_launcher
[ "$(cat cg/cgroup.procs)" = unmodified ]

# A successful write alone is insufficient: membership must change as well.
touch cg/cgroup.controllers
expect_error inherited box_policy_detach_launcher
[ "$(cat cg/cgroup.procs)" = "$$" ]
[ "$(cat "cg$app/cgroup.events")" = 'frozen 1' ]
echo 'Box freezer checks passed'
